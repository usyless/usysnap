package uk.usyless.usysnap.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import uk.usyless.usysnap.R
import uk.usyless.usysnap.data.TimelineDatabase
import uk.usyless.usysnap.data.TimelineRepository
import uk.usyless.usysnap.ui.MainActivity
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated Android service (`android:process=":ai"`) that owns ALL LiteRT-LM native execution.
 *
 * Keeping Gemma 4 E4B and EmbeddingGemma 2 inside `:ai` ensures:
 * 1. The always-running Snap Key listener process NEVER loads LiteRT-LM or OpenCL GPU drivers.
 * 2. When indexing or search completes, `:ai` shuts itself down so Linux immediately reclaims
 *    100% of C++ allocator arenas, mmap'd weights, and Mali OpenCL driver heaps.
 * 3. Any native/driver fault (e.g., incompatible NPU model) is isolated from the main app.
 */
class AiWorkerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Dedicated scope for teardown/unloading so serviceScope.cancel() in onDestroy() never aborts cleanup.
    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val shutdownInitiated = AtomicBoolean(false)
    private val shutdownCleanupDone = CompletableDeferred<Unit>()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private lateinit var database: TimelineDatabase
    private lateinit var repository: TimelineRepository
    private lateinit var modelStorage: ModelStorageManager
    private lateinit var modelManager: LiteRtModelManager
    private lateinit var indexer: TimelineIndexer
    private lateinit var searchEngine: TimelineSearchEngine

    private val foregroundLock = Any()

    @Volatile
    private var activeReplyTo: Messenger? = null

    @Volatile
    private var isInForeground: Boolean = false

    @Volatile
    private var indexingStartPending: Boolean = false

    @Volatile
    private var suppressTimelineUpdateNotification: Boolean = false

    @Volatile
    private var shutdownRequested: Boolean = false

    private var instanceGeneration: Long = 0L

    private var foregroundStartWatchdogJob: Job? = null
    private var activeSearchJob: Job? = null
    @Volatile
    private var activeSearchRequestId: String? = null
    @Volatile
    private var cancelledSearchRequestId: String? = null

    private var indexObserverJob: Job? = null
    private var runtimeObserverJob: Job? = null
    private var itemsObserverJob: Job? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val reply = msg.replyTo
            if (reply != null) {
                activeReplyTo = reply
            }
            val payloadJson = msg.data?.getString(AiWorkerProtocol.KEY_PAYLOAD_JSON)
            val requestId = msg.data?.getString(AiWorkerProtocol.KEY_REQUEST_ID)

            // If this service instance is already tearing down, reject new work instead of hanging callers
            if (shutdownInitiated.get() && msg.what != AiWorkerProtocol.MSG_SHUTDOWN) {
                if (msg.what == AiWorkerProtocol.MSG_RUN_SEARCH || msg.what == AiWorkerProtocol.MSG_INSPECT_MODEL) {
                    sendToMessenger(
                        target = reply ?: activeReplyTo,
                        what = AiWorkerProtocol.MSG_WORKER_ERROR,
                        payloadJson = "AI worker is restarting — please try again.",
                        requestId = requestId,
                    )
                }
                return
            }

            when (msg.what) {
                AiWorkerProtocol.MSG_START_INDEXING -> {
                    if (payloadJson != null) handleStartIndexing(payloadJson)
                }

                AiWorkerProtocol.MSG_STOP_INDEXING -> {
                    indexer.stopIndexing()
                }

                AiWorkerProtocol.MSG_RUN_SEARCH -> {
                    if (payloadJson != null) handleRunSearch(payloadJson, requestId, reply)
                }

                AiWorkerProtocol.MSG_CANCEL_SEARCH -> {
                    handleCancelSearch(requestId, reply)
                }

                AiWorkerProtocol.MSG_INSPECT_MODEL -> {
                    if (payloadJson != null) handleInspectModel(payloadJson, requestId, reply)
                }

                AiWorkerProtocol.MSG_SHUTDOWN -> {
                    handleShutdown(requestId, reply)
                }

                AiWorkerProtocol.MSG_SYNC_STATE -> {
                    val stateToSend = if (indexingStartPending && !indexer.state.value.isRunning) {
                        IndexingState(
                            isRunning = true,
                            phase = IndexingPhase.TRANSCRIBING_PARAKEET,
                            currentDetail = "Preparing timeline for indexing…",
                        )
                    } else {
                        indexer.state.value
                    }
                    sendToMessenger(
                        target = reply ?: activeReplyTo,
                        what = AiWorkerProtocol.MSG_INDEX_STATE,
                        payloadJson = json.encodeToString(IndexingStatePayload.from(stateToSend)),
                    )
                    sendToMessenger(
                        target = reply ?: activeReplyTo,
                        what = AiWorkerProtocol.MSG_RUNTIME_STATUS,
                        payloadJson = json.encodeToString(RuntimeStatusPayload.from(modelManager.runtimeStatus.value)),
                    )
                }
            }
        }
    }

    private val serviceMessenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        instanceGeneration = serviceInstanceGeneration.incrementAndGet()
        cancelPendingProcessKill()
        Log.i(TAG, "Starting isolated :ai worker process (pid=${Process.myPid()})")
        database = TimelineDatabase(this)
        repository = TimelineRepository(this, database)
        modelStorage = ModelStorageManager(this)
        modelManager = LiteRtModelManager(this)
        indexer = TimelineIndexer(this, repository, modelManager)
        searchEngine = TimelineSearchEngine(repository, modelManager)

        indexObserverJob = serviceScope.launch {
            var isFirstEmission = true
            indexer.state.collect { state ->
                if (isFirstEmission && !state.isRunning && state.phase == IndexingPhase.IDLE) {
                    isFirstEmission = false
                    return@collect
                }
                isFirstEmission = false
                if (state.isRunning) {
                    promoteOrUpdateForeground(state)
                } else if (!indexingStartPending) {
                    demoteFromForeground()
                }
                sendToClient(
                    what = AiWorkerProtocol.MSG_INDEX_STATE,
                    payloadJson = json.encodeToString(IndexingStatePayload.from(state)),
                )
                // If indexing finished/cancelled while no UI client is bound, reclaim :ai right away
                if (!state.isRunning && state.phase != IndexingPhase.IDLE && activeReplyTo == null) {
                    handleShutdown()
                }
            }
        }
        runtimeObserverJob = serviceScope.launch {
            modelManager.runtimeStatus.collect { status ->
                sendToClient(
                    what = AiWorkerProtocol.MSG_RUNTIME_STATUS,
                    payloadJson = json.encodeToString(RuntimeStatusPayload.from(status)),
                )
            }
        }
        itemsObserverJob = serviceScope.launch {
            var initialized = false
            repository.items.collect {
                if (initialized && !suppressTimelineUpdateNotification) {
                    sendToClient(what = AiWorkerProtocol.MSG_TIMELINE_UPDATED, payloadJson = null)
                }
                initialized = true
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_FOREGROUND_INDEXING -> {
                val current = indexer.state.value
                val initial = if (current.isRunning) {
                    current
                } else {
                    indexingStartPending = true
                    IndexingState(
                        isRunning = true,
                        phase = IndexingPhase.TRANSCRIBING_PARAKEET,
                        currentDetail = "Starting on-device indexing…",
                    )
                }
                promoteOrUpdateForeground(initial)
                if (!current.isRunning) {
                    foregroundStartWatchdogJob?.cancel()
                    foregroundStartWatchdogJob = serviceScope.launch {
                        kotlinx.coroutines.delay(START_FOREGROUND_WATCHDOG_MS)
                        if (indexingStartPending && !indexer.state.value.isRunning) {
                            Log.w(TAG, "Foreground indexing start timed out before MSG_START_INDEXING arrived")
                            indexingStartPending = false
                            demoteFromForeground()
                            if (activeReplyTo == null && activeSearchJob?.isActive != true) {
                                handleShutdown()
                            }
                        }
                    }
                }
            }

            ACTION_CANCEL_INDEXING -> {
                Log.i(TAG, "User cancelled indexing from notification")
                foregroundStartWatchdogJob?.cancel()
                foregroundStartWatchdogJob = null
                indexingStartPending = false
                if (indexer.state.value.isRunning) {
                    // Keep foreground notification visible showing "Cancelling indexing…"
                    // until the active model finishes stopping and emits CANCELLED.
                    indexer.stopIndexing()
                } else {
                    demoteFromForeground()
                    if (activeReplyTo == null) {
                        handleShutdown()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = serviceMessenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        activeReplyTo = null
        // If no foreground indexing or search is active when the last client unbinds, reclaim :ai
        // promptly even if the service was previously started via startForegroundService().
        if (!indexer.state.value.isRunning && activeSearchJob?.isActive != true) {
            handleShutdown()
        }
        return false
    }

    private fun handleStartIndexing(payloadJson: String) {
        foregroundStartWatchdogJob?.cancel()
        foregroundStartWatchdogJob = null
        indexingStartPending = true
        serviceScope.launch {
            try {
                val req = json.decodeFromString<StartIndexingPayload>(payloadJson)
                promoteOrUpdateForeground(
                    IndexingState(
                        isRunning = true,
                        phase = if (req.forceSuggestionsRefresh) IndexingPhase.GENERATING_SUGGESTIONS else IndexingPhase.TRANSCRIBING_PARAKEET,
                        currentDetail = "Preparing timeline for indexing…",
                    ),
                )
                // Always reload latest SQLite rows written by the main process and recover stale rows
                repository.load(recoverInterrupted = true)
                indexer.startIndexing(
                    settings = req.settings.toAppSettings(),
                    forceSuggestionsRefresh = req.forceSuggestionsRefresh,
                )
                indexingStartPending = false
                if (!indexer.state.value.isRunning) {
                    demoteFromForeground()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed starting indexing in :ai", t)
                indexingStartPending = false
                demoteFromForeground()
                sendToClient(
                    what = AiWorkerProtocol.MSG_WORKER_ERROR,
                    payloadJson = t.message ?: t.javaClass.simpleName,
                )
            }
        }
    }

    private fun handleRunSearch(payloadJson: String, requestId: String?, replyTo: Messenger?) {
        cancelledSearchRequestId = null
        activeSearchRequestId = requestId
        activeSearchJob = serviceScope.launch {
            try {
                val req = json.decodeFromString<RunSearchPayload>(payloadJson)
                if (req.modePreference != SearchModePreference.STANDALONE_CHAT) {
                    suppressTimelineUpdateNotification = true
                    try {
                        repository.load(
                            pruneDeletedMedia = false,
                            pruneExpiredSuggestions = false,
                        )
                    } finally {
                        suppressTimelineUpdateNotification = false
                    }
                }
                val result = searchEngine.search(
                    rawQuery = req.query,
                    settings = req.settings.toAppSettings(),
                    modePreference = req.modePreference,
                    chatSessionId = req.chatSessionId,
                    priorTurns = req.priorTurns,
                    onProgress = { progressMsg ->
                        if (cancelledSearchRequestId != requestId) {
                            sendToMessenger(
                                target = replyTo ?: activeReplyTo,
                                what = AiWorkerProtocol.MSG_SEARCH_PROGRESS,
                                payloadJson = progressMsg,
                                requestId = requestId,
                            )
                        }
                    },
                )
                if (cancelledSearchRequestId == requestId) {
                    throw CancellationException("Query cancelled")
                }
                val wire = SearchResultPayload(
                    query = result.query,
                    mode = result.mode,
                    temporalLabel = result.temporalLabel,
                    usedSemanticSearch = result.usedSemanticSearch,
                    hits = result.hits.map { hit ->
                        SearchHitWire(
                            itemId = hit.item.id,
                            score = hit.score,
                            bestSnippet = hit.bestSnippet,
                        )
                    },
                    structuredAnswer = result.structuredAnswer?.let { ans ->
                        StructuredAnswerWire(
                            answer = ans.answer,
                            keyPoints = ans.keyPoints,
                            datesOrTimes = ans.datesOrTimes,
                            locations = ans.locations,
                            citedItemIds = ans.citedItems.map { it.id },
                        )
                    },
                    statusNote = result.statusNote,
                    contextTokensUsed = result.contextTokensUsed,
                    contextMaxTokens = result.contextMaxTokens,
                    contextLimitReached = result.contextLimitReached,
                )
                sendToMessenger(
                    target = replyTo ?: activeReplyTo,
                    what = AiWorkerProtocol.MSG_SEARCH_RESULT,
                    payloadJson = json.encodeToString(wire),
                    requestId = requestId,
                )
            } catch (_: CancellationException) {
                Log.i(TAG, "Search cancelled in :ai (reqId=$requestId)")
                // Cancellation reply is sent either here or by handleCancelSearch for this exact reqId
                if (cancelledSearchRequestId != requestId) {
                    sendToMessenger(
                        target = replyTo ?: activeReplyTo,
                        what = AiWorkerProtocol.MSG_SEARCH_CANCELLED,
                        payloadJson = null,
                        requestId = requestId,
                    )
                }
            } catch (t: Throwable) {
                if (cancelledSearchRequestId == requestId) {
                    Log.i(TAG, "Search interrupted during cancel in :ai (reqId=$requestId)")
                } else {
                    Log.e(TAG, "Search failed in :ai", t)
                    sendToMessenger(
                        target = replyTo ?: activeReplyTo,
                        what = AiWorkerProtocol.MSG_WORKER_ERROR,
                        payloadJson = t.message ?: t.javaClass.simpleName,
                        requestId = requestId,
                    )
                }
            } finally {
                if (activeSearchRequestId == requestId) {
                    activeSearchJob = null
                    activeSearchRequestId = null
                }
            }
        }
    }

    private fun handleCancelSearch(requestId: String?, replyTo: Messenger?) {
        val activeId = activeSearchRequestId
        val job = activeSearchJob
        // Ignore stale cancellation requests for a search that already completed while a newer
        // search is active so we never cancel or hang the newer search.
        if (requestId != null && activeId != null && requestId != activeId) {
            Log.i(TAG, "Ignoring stale cancel for reqId=$requestId (active=$activeId)")
            sendToMessenger(
                target = replyTo ?: activeReplyTo,
                what = AiWorkerProtocol.MSG_SEARCH_CANCELLED,
                payloadJson = null,
                requestId = requestId,
            )
            return
        }
        val targetReqId = requestId ?: activeId
        if (job == null || !job.isActive) {
            sendToMessenger(
                target = replyTo ?: activeReplyTo,
                what = AiWorkerProtocol.MSG_SEARCH_CANCELLED,
                payloadJson = null,
                requestId = targetReqId,
            )
            return
        }
        Log.i(TAG, "Cancelling active search in :ai (reqId=$targetReqId)")
        cancelledSearchRequestId = targetReqId
        modelManager.cancelActiveInference()
        job.cancel()
        serviceScope.launch {
            try {
                job.join()
            } catch (_: Throwable) {}
            try {
                modelManager.unloadAll()
            } catch (_: Throwable) {}
            if (cancelledSearchRequestId == targetReqId) {
                cancelledSearchRequestId = null
            }
            sendToMessenger(
                target = replyTo ?: activeReplyTo,
                what = AiWorkerProtocol.MSG_SEARCH_CANCELLED,
                payloadJson = null,
                requestId = targetReqId,
            )
        }
    }

    private fun handleInspectModel(payloadJson: String, requestId: String?, replyTo: Messenger?) {
        serviceScope.launch {
            try {
                val req = json.decodeFromString<InspectModelPayload>(payloadJson)
                val file = File(req.modelPath)
                val inspected = modelStorage.inspectModelPath(file.absolutePath)?.let { info ->
                    if (!req.displayNameOverride.isNullOrBlank()) {
                        info.copy(displayName = req.displayNameOverride)
                    } else {
                        info
                    }
                }
                val encoded = inspected?.let { json.encodeToString(InspectedModelPayload.from(it)) }
                sendToMessenger(
                    target = replyTo ?: activeReplyTo,
                    what = AiWorkerProtocol.MSG_INSPECT_RESULT,
                    payloadJson = encoded,
                    requestId = requestId,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Inspect failed in :ai", t)
                sendToMessenger(
                    target = replyTo ?: activeReplyTo,
                    what = AiWorkerProtocol.MSG_WORKER_ERROR,
                    payloadJson = t.message ?: t.javaClass.simpleName,
                    requestId = requestId,
                )
            }
        }
    }

    private fun handleShutdown(requestId: String? = null, replyTo: Messenger? = null) {
        shutdownRequested = true
        val target = replyTo ?: activeReplyTo
        // Give the client time to receive MSG_SHUTDOWN_ACK and unbind before force-killing
        // (onDestroy() tightens the kill delay to 50ms as soon as unbind completes).
        val killDelayMs = if (target != null && requestId != null) 500L else 150L
        startShutdownCleanup(forceKillAfterMs = killDelayMs)
        if (target != null && requestId != null) {
            shutdownScope.launch {
                shutdownCleanupDone.await()
                sendToMessenger(
                    target = target,
                    what = AiWorkerProtocol.MSG_SHUTDOWN_ACK,
                    payloadJson = null,
                    requestId = requestId,
                )
            }
        }
    }

    private fun startShutdownCleanup(forceKillAfterMs: Long) {
        if (!shutdownInitiated.compareAndSet(false, true)) return
        shutdownScope.launch {
            Log.i(TAG, "Shutting down :ai process so Linux reclaims all native/GPU memory")
            try {
                indexObserverJob?.cancel()
                runtimeObserverJob?.cancel()
                itemsObserverJob?.cancel()
                activeSearchJob?.cancel()
                // Only call stopIndexing() if a run is still active; preserve terminal ERROR / DONE states
                if (indexer.state.value.isRunning) {
                    indexer.stopIndexing()
                }
                modelManager.cancelActiveInference()
                withTimeoutOrNull(UNLOAD_TIMEOUT_MS) {
                    modelManager.unloadAll()
                }
            } catch (_: Throwable) {}
            demoteFromForeground()
            try { database.close() } catch (_: Throwable) {}
            shutdownCleanupDone.complete(Unit)
            stopSelf()
            scheduleProcessKill(forceKillAfterMs, expectedGen = instanceGeneration)
        }
    }

    private fun promoteOrUpdateForeground(state: IndexingState) {
        synchronized(foregroundLock) {
            ensureIndexingChannel(this)
            val notification = buildIndexingNotification(state)
            if (!isInForeground) {
                try {
                    startForeground(
                        NOTIFICATION_ID_INDEXING,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                    isInForeground = true
                } catch (e: Throwable) {
                    Log.w(TAG, "Could not promote :ai to foreground service", e)
                }
            } else {
                try {
                    getSystemService(NotificationManager::class.java)
                        ?.notify(NOTIFICATION_ID_INDEXING, notification)
                } catch (_: Throwable) {}
            }
        }
    }

    private fun demoteFromForeground() {
        synchronized(foregroundLock) {
            if (isInForeground) {
                isInForeground = false
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Throwable) {}
            }
            try {
                getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_INDEXING)
            } catch (_: Throwable) {}
        }
    }

    private fun buildIndexingNotification(state: IndexingState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentPi = PendingIntent.getActivity(
            this,
            101,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val indeterminate = state.isCancelling || state.totalCount <= 1
        val detail = state.currentDetail.ifBlank { state.phase.label }

        val builder = Notification.Builder(this, CHANNEL_INDEXING)
            .setSmallIcon(R.drawable.ic_stat_snap)
            .setContentTitle(state.phase.label)
            .setContentText(detail)
            .setContentIntent(contentPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(
                if (indeterminate) 0 else state.totalCount.coerceAtLeast(1),
                if (indeterminate) 0 else state.completedCount.coerceIn(0, state.totalCount.coerceAtLeast(1)),
                indeterminate,
            )

        if (!state.isCancelling) {
            val cancelIntent = Intent(this, AiWorkerService::class.java).apply {
                action = ACTION_CANCEL_INDEXING
            }
            val cancelPi = PendingIntent.getService(
                this,
                102,
                cancelIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(Notification.Action.Builder(null, "Cancel", cancelPi).build())
        }

        return builder.build()
    }

    private fun sendToClient(what: Int, payloadJson: String?, requestId: String? = null) {
        sendToMessenger(activeReplyTo, what, payloadJson, requestId)
    }

    private fun sendToMessenger(
        target: Messenger?,
        what: Int,
        payloadJson: String?,
        requestId: String? = null,
    ) {
        val dest = target ?: return
        val msg = Message.obtain(null, what).apply {
            data = Bundle().apply {
                if (payloadJson != null) putString(AiWorkerProtocol.KEY_PAYLOAD_JSON, payloadJson)
                if (requestId != null) putString(AiWorkerProtocol.KEY_REQUEST_ID, requestId)
            }
        }
        try {
            dest.send(msg)
        } catch (_: DeadObjectException) {
            if (activeReplyTo === dest) {
                activeReplyTo = null
            }
        } catch (_: Exception) {
            // Client disconnected
        }
    }

    override fun onDestroy() {
        val indexingActive = isInForeground || indexer.state.value.isRunning
        val myGen = instanceGeneration
        activeReplyTo = null
        demoteFromForeground()
        indexObserverJob?.cancel()
        runtimeObserverJob?.cancel()
        itemsObserverJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()

        // Unconditionally unload models, close SQLite, and kill :ai on destroy unless indexing
        // foreground is active — prevents unbind/MSG_SHUTDOWN races from leaving :ai cached
        // holding OpenCL/mmap allocations, without relying on the cancelled serviceScope.
        if (!indexingActive || shutdownRequested) {
            if (shutdownInitiated.get()) {
                shutdownScope.launch {
                    shutdownCleanupDone.await()
                    scheduleProcessKill(POST_DESTROY_KILL_DELAY_MS, expectedGen = myGen)
                }
            } else {
                startShutdownCleanup(forceKillAfterMs = POST_DESTROY_KILL_DELAY_MS)
            }
        } else {
            try { database.close() } catch (_: Throwable) {}
        }
    }

    companion object {
        private const val TAG = "AiWorkerService"
        private const val UNLOAD_TIMEOUT_MS = 4_000L
        private const val POST_DESTROY_KILL_DELAY_MS = 50L
        private const val START_FOREGROUND_WATCHDOG_MS = 15_000L
        const val ACTION_START_FOREGROUND_INDEXING = "uk.usyless.usysnap.action.START_FOREGROUND_INDEXING"
        const val ACTION_CANCEL_INDEXING = "uk.usyless.usysnap.action.CANCEL_INDEXING"
        const val CHANNEL_INDEXING = "usysnap_indexing_progress"
        private const val NOTIFICATION_ID_INDEXING = 1003

        private val serviceInstanceGeneration = AtomicLong(0L)
        private val mainHandler = Handler(Looper.getMainLooper())
        private var pendingKillRunnable: Runnable? = null

        private fun cancelPendingProcessKill() {
            mainHandler.post {
                pendingKillRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingKillRunnable = null
            }
        }

        private fun scheduleProcessKill(delayMs: Long, expectedGen: Long) {
            mainHandler.post {
                if (serviceInstanceGeneration.get() != expectedGen) return@post
                pendingKillRunnable?.let { mainHandler.removeCallbacks(it) }
                val runnable = Runnable {
                    if (serviceInstanceGeneration.get() == expectedGen) {
                        Process.killProcess(Process.myPid())
                    }
                }
                pendingKillRunnable = runnable
                mainHandler.postDelayed(runnable, delayMs)
            }
        }

        fun ensureIndexingChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_INDEXING,
                    "Mind Timeline Indexing",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Shows progress and a Cancel button while on-device AI indexing is active."
                    setShowBadge(false)
                },
            )
        }
    }
}
