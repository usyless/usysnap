package uk.usyless.usysnap.ai

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.TimelineRepository
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Main-process client for [AiWorkerService] (`android:process=":ai"`).
 *
 * Binds lazily only when an AI task starts, reloads SQLite whenever `:ai` writes updates,
 * and unbinds + requests process shutdown after a short grace period (or immediately when idle)
 * so Android reclaims 100% of LiteRT-LM / OpenCL GPU memory while the Snap Key listener stays lean.
 */
class AiWorkerClient(
    private val context: Context,
    private val timelineRepository: TimelineRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bindMutex = Mutex()
    private val jobLock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _indexingState = MutableStateFlow(IndexingState())
    val indexingState: StateFlow<IndexingState> = _indexingState.asStateFlow()

    private val _runtimeStatus = MutableStateFlow(ModelRuntimeStatus())
    val runtimeStatus: StateFlow<ModelRuntimeStatus> = _runtimeStatus.asStateFlow()

    @Volatile
    private var remoteMessenger: Messenger? = null
    @Volatile
    private var isBound = false
    @Volatile
    private var pendingConnect: CompletableDeferred<Messenger>? = null
    @Volatile
    private var idleShutdownJob: Job? = null
    @Volatile
    private var cancelWatchdogJob: Job? = null
    @Volatile
    private var searchCancelWatchdogJob: Job? = null
    @Volatile
    private var timelineReloadJob: Job? = null

    @Volatile
    private var activeSearchRequestId: String? = null

    @Volatile
    private var isAppInBackground: Boolean = false

    private val pendingSearches = ConcurrentHashMap<String, CompletableDeferred<SearchResultPayload>>()
    private val searchProgressCallbacks = ConcurrentHashMap<String, (String) -> Unit>()
    private val pendingInspections = ConcurrentHashMap<String, CompletableDeferred<InspectedModelInfo?>>()
    private val pendingShutdownAcks = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val payload = msg.data?.getString(AiWorkerProtocol.KEY_PAYLOAD_JSON)
            val reqId = msg.data?.getString(AiWorkerProtocol.KEY_REQUEST_ID)

            when (msg.what) {
                AiWorkerProtocol.MSG_INDEX_STATE -> {
                    if (payload != null) {
                        val decoded = runCatching {
                            json.decodeFromString<IndexingStatePayload>(payload).toDomain()
                        }.getOrNull()
                        if (decoded != null) {
                            _indexingState.value = decoded
                            if (!decoded.isRunning && decoded.phase != IndexingPhase.IDLE) {
                                cancelWatchdogJob?.cancel()
                                cancelWatchdogJob = null
                                timelineReloadJob?.cancel()
                                scope.launch {
                                    timelineRepository.load(pruneDeletedMedia = false)
                                    scheduleShutdownIfIdle(delayMs = POST_INDEX_SHUTDOWN_DELAY_MS)
                                }
                            }
                        }
                    }
                }

                AiWorkerProtocol.MSG_RUNTIME_STATUS -> {
                    if (payload != null) {
                        runCatching {
                            json.decodeFromString<RuntimeStatusPayload>(payload).toDomain()
                        }.getOrNull()?.let { _runtimeStatus.value = it }
                    }
                }

                AiWorkerProtocol.MSG_TIMELINE_UPDATED -> {
                    timelineReloadJob?.cancel()
                    timelineReloadJob = scope.launch {
                        delay(200L)
                        timelineRepository.load(pruneDeletedMedia = false)
                    }
                }

                AiWorkerProtocol.MSG_SEARCH_PROGRESS -> {
                    if (reqId != null && payload != null) {
                        searchProgressCallbacks[reqId]?.invoke(payload)
                    }
                }

                AiWorkerProtocol.MSG_SEARCH_RESULT -> {
                    if (reqId != null && payload != null) {
                        searchCancelWatchdogJob?.cancel()
                        searchCancelWatchdogJob = null
                        if (activeSearchRequestId == reqId) activeSearchRequestId = null
                        val parsed = runCatching {
                            json.decodeFromString<SearchResultPayload>(payload)
                        }.getOrNull()
                        val deferred = pendingSearches.remove(reqId)
                        searchProgressCallbacks.remove(reqId)
                        if (parsed != null) {
                            deferred?.complete(parsed)
                        } else {
                            deferred?.completeExceptionally(IllegalStateException("Invalid search payload"))
                        }
                        if (isAppInBackground &&
                            !_indexingState.value.isRunning &&
                            pendingSearches.isEmpty() &&
                            pendingInspections.isEmpty()
                        ) {
                            // App moved to background while this search was in-flight; unload :ai immediately.
                            shutdownWorkerNow()
                        } else {
                            // Keep the last search/chat model temporarily warm for fast follow-ups!
                            scheduleShutdownIfIdle(delayMs = SEARCH_KEEP_ALIVE_MS)
                        }
                    }
                }

                AiWorkerProtocol.MSG_SEARCH_CANCELLED -> {
                    searchCancelWatchdogJob?.cancel()
                    searchCancelWatchdogJob = null
                    val id = reqId ?: activeSearchRequestId
                    if (id != null) {
                        if (activeSearchRequestId == id) activeSearchRequestId = null
                        pendingSearches.remove(id)?.completeExceptionally(CancellationException("Query cancelled"))
                        searchProgressCallbacks.remove(id)
                    } else {
                        pendingSearches.keys.toList().forEach { key ->
                            pendingSearches.remove(key)?.completeExceptionally(CancellationException("Query cancelled"))
                            searchProgressCallbacks.remove(key)
                        }
                        activeSearchRequestId = null
                    }
                    scheduleShutdownIfIdle(delayMs = POST_INDEX_SHUTDOWN_DELAY_MS)
                }

                AiWorkerProtocol.MSG_INSPECT_RESULT -> {
                    if (reqId != null) {
                        val parsed = payload?.let {
                            runCatching {
                                json.decodeFromString<InspectedModelPayload>(it).toDomain()
                            }.getOrNull()
                        }
                        pendingInspections.remove(reqId)?.complete(parsed)
                        scheduleShutdownIfIdle(delayMs = POST_INDEX_SHUTDOWN_DELAY_MS)
                    }
                }

                AiWorkerProtocol.MSG_SHUTDOWN_ACK -> {
                    if (reqId != null) {
                        pendingShutdownAcks.remove(reqId)?.complete(Unit)
                    } else {
                        pendingShutdownAcks.keys.toList().forEach { key ->
                            pendingShutdownAcks.remove(key)?.complete(Unit)
                        }
                    }
                }

                AiWorkerProtocol.MSG_WORKER_ERROR -> {
                    val err = IllegalStateException(payload ?: "AI worker error")
                    if (reqId != null) {
                        searchCancelWatchdogJob?.cancel()
                        searchCancelWatchdogJob = null
                        if (activeSearchRequestId == reqId) activeSearchRequestId = null
                        pendingSearches.remove(reqId)?.completeExceptionally(err)
                        searchProgressCallbacks.remove(reqId)
                        pendingInspections.remove(reqId)?.completeExceptionally(err)
                    } else if (_indexingState.value.isRunning) {
                        _indexingState.value = _indexingState.value.copy(
                            isRunning = false,
                            isCancelling = false,
                            phase = IndexingPhase.ERROR,
                            lastError = err.message,
                        )
                    }
                    scheduleShutdownIfIdle(delayMs = POST_INDEX_SHUTDOWN_DELAY_MS)
                }
            }
        }
    }

    private val clientMessenger = Messenger(incomingHandler)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val pending = pendingConnect
            if (pending == null || pending.isCompleted) {
                // Binding completed after connectLocked() timed out or was cancelled; unbind immediately.
                try {
                    context.unbindService(this)
                } catch (_: Exception) {}
                return
            }
            val messenger = Messenger(service)
            remoteMessenger = messenger
            isBound = true
            pendingConnect = null
            pending.complete(messenger)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, ":ai worker process disconnected")
            handleUnexpectedDisconnect("AI worker process exited unexpectedly (try GPU or CPU backend).")
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, ":ai worker binding died")
            handleUnexpectedDisconnect("AI worker process stopped unexpectedly.")
        }
    }

    fun startIndexing(settings: AppSettings, forceSuggestionsRefresh: Boolean = false) {
        if (_indexingState.value.isRunning) return
        _indexingState.value = IndexingState(
            isRunning = true,
            isCancelling = false,
            phase = if (forceSuggestionsRefresh) IndexingPhase.GENERATING_SUGGESTIONS else IndexingPhase.TRANSCRIBING_PARAKEET,
            currentDetail = "Starting isolated AI worker…",
        )
        scope.launch {
            synchronized(jobLock) {
                idleShutdownJob?.cancel()
                idleShutdownJob = null
                cancelWatchdogJob?.cancel()
                cancelWatchdogJob = null
            }
            var foregroundStarted = false
            try {
                // Promote :ai to a short-lived foreground service while indexing is active
                // so switching apps or locking the screen does not kill Gemma 4 / EmbeddingGemma 2 mid-run.
                try {
                    context.startForegroundService(
                        Intent(context, AiWorkerService::class.java).apply {
                            action = AiWorkerService.ACTION_START_FOREGROUND_INDEXING
                        },
                    )
                    foregroundStarted = true
                } catch (_: Exception) {}
                val remote = ensureConnected()
                val payload = StartIndexingPayload(
                    settings = AiSettingsPayload.from(settings),
                    forceSuggestionsRefresh = forceSuggestionsRefresh,
                )
                sendRemote(
                    remote = remote,
                    what = AiWorkerProtocol.MSG_START_INDEXING,
                    payloadJson = json.encodeToString(payload),
                )
            } catch (t: Throwable) {
                if (foregroundStarted) {
                    try {
                        context.startService(
                            Intent(context, AiWorkerService::class.java).apply {
                                action = AiWorkerService.ACTION_CANCEL_INDEXING
                            },
                        )
                    } catch (_: Exception) {}
                }
                _indexingState.value = IndexingState(
                    isRunning = false,
                    isCancelling = false,
                    phase = IndexingPhase.ERROR,
                    lastError = t.message ?: "Failed to start AI worker",
                )
            }
        }
    }

    fun stopIndexing() {
        val current = _indexingState.value
        if (!current.isRunning || current.isCancelling) return

        // Immediate UI feedback while :ai interrupts native inference & unloads the model
        _indexingState.value = current.copy(
            isRunning = true,
            isCancelling = true,
            phase = IndexingPhase.CANCELLING,
            currentDetail = "Stopping active model & freeing memory…",
        )

        scope.launch {
            val remote = remoteMessenger
            if (remote != null) {
                try {
                    sendRemote(remote, AiWorkerProtocol.MSG_STOP_INDEXING, null)
                } catch (_: Exception) {}
                // Safety watchdog in case a native GPU call takes unusually long to unwind
                cancelWatchdogJob?.cancel()
                cancelWatchdogJob = scope.launch {
                    delay(15_000L)
                    if (_indexingState.value.isCancelling) {
                        shutdownLocked()
                        _indexingState.value = IndexingState(
                            isRunning = false,
                            isCancelling = false,
                            phase = IndexingPhase.CANCELLED,
                            currentDetail = "Indexing stopped.",
                        )
                    }
                }
            } else {
                _indexingState.value = IndexingState(
                    isRunning = false,
                    isCancelling = false,
                    phase = IndexingPhase.CANCELLED,
                    currentDetail = "Indexing stopped.",
                )
            }
        }
    }

    suspend fun search(
        query: String,
        settings: AppSettings,
        modePreference: SearchModePreference,
        chatSessionId: String? = null,
        priorTurns: List<ChatTurnContextWire> = emptyList(),
        onProgress: (String) -> Unit,
    ): TimelineSearchResult {
        idleShutdownJob?.cancel()
        val remote = ensureConnected()
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<SearchResultPayload>()
        activeSearchRequestId = reqId
        pendingSearches[reqId] = deferred
        searchProgressCallbacks[reqId] = onProgress

        val wire = try {
            val payload = RunSearchPayload(
                query = query,
                modePreference = modePreference,
                settings = AiSettingsPayload.from(settings),
                chatSessionId = chatSessionId,
                priorTurns = priorTurns,
            )
            sendRemote(
                remote = remote,
                what = AiWorkerProtocol.MSG_RUN_SEARCH,
                payloadJson = json.encodeToString(payload),
                requestId = reqId,
            )
            deferred.await()
        } finally {
            pendingSearches.remove(reqId)
            searchProgressCallbacks.remove(reqId)
            if (activeSearchRequestId == reqId) {
                activeSearchRequestId = null
            }
        }
        val itemsById = timelineRepository.items.value.associateBy { it.id }

        val hits = wire.hits.mapNotNull { h ->
            val item = itemsById[h.itemId] ?: return@mapNotNull null
            ScoredTimelineHit(item = item, score = h.score, bestSnippet = h.bestSnippet)
        }
        val structured = wire.structuredAnswer?.let { ans ->
            StructuredMindAnswer(
                answer = ans.answer,
                keyPoints = ans.keyPoints,
                datesOrTimes = ans.datesOrTimes,
                locations = ans.locations,
                citedItems = ans.citedItemIds.mapNotNull { itemsById[it] },
            )
        }
        return TimelineSearchResult(
            query = wire.query,
            mode = wire.mode,
            temporalLabel = wire.temporalLabel,
            usedSemanticSearch = wire.usedSemanticSearch,
            hits = hits,
            structuredAnswer = structured,
            statusNote = wire.statusNote,
            contextTokensUsed = wire.contextTokensUsed,
            contextMaxTokens = wire.contextMaxTokens,
            contextLimitReached = wire.contextLimitReached,
        )
    }

    /**
     * Immediately interrupts an in-flight search or Mind Space chat query in `:ai`
     * (via `Conversation.cancelProcess()`) and unloads the active model.
     */
    fun cancelActiveSearch() {
        val reqId = activeSearchRequestId ?: pendingSearches.keys.firstOrNull()
        scope.launch {
            val remote = remoteMessenger
            if (remote != null) {
                try {
                    sendRemote(
                        remote = remote,
                        what = AiWorkerProtocol.MSG_CANCEL_SEARCH,
                        payloadJson = null,
                        requestId = reqId,
                    )
                } catch (_: Exception) {}
                searchCancelWatchdogJob?.cancel()
                searchCancelWatchdogJob = scope.launch {
                    delay(15_000L)
                    if (pendingSearches.isNotEmpty()) {
                        shutdownLocked()
                        pendingSearches.keys.toList().forEach { key ->
                            pendingSearches.remove(key)?.completeExceptionally(CancellationException("Query cancelled"))
                            searchProgressCallbacks.remove(key)
                        }
                        activeSearchRequestId = null
                    }
                }
            } else {
                pendingSearches.keys.toList().forEach { key ->
                    pendingSearches.remove(key)?.completeExceptionally(CancellationException("Query cancelled"))
                    searchProgressCallbacks.remove(key)
                }
                activeSearchRequestId = null
            }
        }
    }

    fun notifyAppForegrounded() {
        isAppInBackground = false
    }

    /**
     * Called when the UI moves to background so warm search/chat models do not linger in RAM
     * when the user is no longer actively interacting with the app (active indexing is untouched).
     */
    fun notifyAppBackgrounded() {
        isAppInBackground = true
        if (!_indexingState.value.isRunning &&
            pendingSearches.isEmpty() &&
            pendingInspections.isEmpty() &&
            isBound
        ) {
            shutdownWorkerNow()
        }
    }

    suspend fun inspectModelInWorker(
        modelPath: String,
        displayNameOverride: String? = null,
    ): InspectedModelInfo? {
        idleShutdownJob?.cancel()
        val remote = ensureConnected()
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<InspectedModelInfo?>()
        pendingInspections[reqId] = deferred

        return try {
            val payload = InspectModelPayload(
                modelPath = modelPath,
                displayNameOverride = displayNameOverride,
            )
            sendRemote(
                remote = remote,
                what = AiWorkerProtocol.MSG_INSPECT_MODEL,
                payloadJson = json.encodeToString(payload),
                requestId = reqId,
            )
            deferred.await()
        } finally {
            pendingInspections.remove(reqId)
        }
    }

    /**
     * Returns true if the isolated `:ai` process is currently alive (for example, continuing a
     * foreground indexing run after Android killed and recreated the cached main process).
     */
    fun isAiProcessRunning(): Boolean {
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        val target = "${context.packageName}:ai"
        return runCatching {
            am.runningAppProcesses?.any { it.processName == target } == true
        }.getOrDefault(false)
    }

    /**
     * Re-binds to an already-running `:ai` process (e.g. after main process recreation during
     * foreground indexing) and syncs its live indexing/runtime status back to the UI.
     */
    fun reattachIfWorkerRunning() {
        if (!isAiProcessRunning()) return
        scope.launch {
            try {
                val remote = ensureConnected()
                sendRemote(remote, AiWorkerProtocol.MSG_SYNC_STATE, null)
            } catch (_: Throwable) {
                // Worker exited before reattach completed
            }
        }
    }

    /**
     * Immediately unbinds and shuts down the `:ai` process so the OS reclaims all native/GPU RAM.
     */
    fun shutdownWorkerNow() {
        scope.launch {
            shutdownWorkerAndWait()
        }
    }

    /**
     * Immediately shuts down `:ai` and suspends until `:ai` acknowledges that all native models
     * are unloaded and its SQLite database connection is closed (or disconnects / times out),
     * then unbinds so `:ai` exits cleanly without racing main-process DB operations.
     */
    suspend fun shutdownWorkerAndWait() {
        idleShutdownJob?.cancel()
        shutdownLocked(onlyIfIdle = false)
    }

    private fun scheduleShutdownIfIdle(delayMs: Long) {
        synchronized(jobLock) {
            idleShutdownJob?.cancel()
            idleShutdownJob = scope.launch {
                delay(delayMs)
                shutdownLocked(onlyIfIdle = true)
            }
        }
    }

    private suspend fun shutdownLocked(onlyIfIdle: Boolean = false) {
        bindMutex.withLock {
            if (onlyIfIdle && (
                    _indexingState.value.isRunning ||
                        pendingSearches.isNotEmpty() ||
                        pendingInspections.isNotEmpty()
                    )
            ) {
                return@withLock
            }

            // If a forced shutdown is requested while `:ai` is still alive from before a main-process
            // restart (unbound), bind first so we cleanly stop indexing & close its SQLite handle.
            var remote = remoteMessenger
            if (remote == null && !onlyIfIdle && isAiProcessRunning()) {
                remote = runCatching { connectLocked() }.getOrNull()
            }

            if (remote != null) {
                val reqId = UUID.randomUUID().toString()
                val ack = CompletableDeferred<Unit>()
                pendingShutdownAcks[reqId] = ack
                val sent = try {
                    sendRemote(remote, AiWorkerProtocol.MSG_SHUTDOWN, null, requestId = reqId)
                    true
                } catch (_: Exception) {
                    pendingShutdownAcks.remove(reqId)
                    false
                }
                if (sent) {
                    withTimeoutOrNull(SHUTDOWN_ACK_TIMEOUT_MS) {
                        ack.await()
                    }
                    pendingShutdownAcks.remove(reqId)
                }
            }
            if (isBound) {
                try {
                    context.unbindService(connection)
                } catch (_: Exception) {}
            }
            isBound = false
            remoteMessenger = null
            _runtimeStatus.value = ModelRuntimeStatus()

            // Forced shutdown must never leave UI state wedged on an active indexing/search/inspect
            if (!onlyIfIdle) {
                cancelWatchdogJob?.cancel()
                cancelWatchdogJob = null
                searchCancelWatchdogJob?.cancel()
                searchCancelWatchdogJob = null
                activeSearchRequestId = null
                if (_indexingState.value.isRunning) {
                    _indexingState.value = IndexingState(
                        isRunning = false,
                        isCancelling = false,
                        phase = IndexingPhase.CANCELLED,
                        currentDetail = "Indexing stopped.",
                    )
                }
                val cancelErr = CancellationException("AI worker shut down")
                pendingSearches.keys.toList().forEach { id ->
                    pendingSearches.remove(id)?.completeExceptionally(cancelErr)
                    searchProgressCallbacks.remove(id)
                }
                pendingInspections.keys.toList().forEach { id ->
                    pendingInspections.remove(id)?.completeExceptionally(cancelErr)
                }
            }
        }
    }

    private suspend fun ensureConnected(): Messenger = bindMutex.withLock {
        connectLocked()
    }

    private suspend fun connectLocked(): Messenger {
        remoteMessenger?.let { return it }
        val deferred = CompletableDeferred<Messenger>()
        pendingConnect = deferred

        val intent = Intent(context, AiWorkerService::class.java)
        val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            pendingConnect = null
            error("Unable to bind to isolated :ai worker service.")
        }
        return try {
            withTimeout(10_000L) {
                deferred.await()
            }
        } catch (t: Throwable) {
            if (pendingConnect === deferred) {
                pendingConnect = null
            }
            try {
                context.unbindService(connection)
            } catch (_: Exception) {}
            isBound = false
            remoteMessenger = null
            throw t
        }
    }

    private fun sendRemote(
        remote: Messenger,
        what: Int,
        payloadJson: String?,
        requestId: String? = null,
    ) {
        val msg = Message.obtain(null, what).apply {
            replyTo = clientMessenger
            data = Bundle().apply {
                if (payloadJson != null) putString(AiWorkerProtocol.KEY_PAYLOAD_JSON, payloadJson)
                if (requestId != null) putString(AiWorkerProtocol.KEY_REQUEST_ID, requestId)
            }
        }
        remote.send(msg)
    }

    private fun handleUnexpectedDisconnect(reason: String) {
        remoteMessenger = null
        isBound = false
        pendingConnect?.completeExceptionally(IllegalStateException(reason))
        pendingConnect = null
        _runtimeStatus.value = ModelRuntimeStatus()

        cancelWatchdogJob?.cancel()
        cancelWatchdogJob = null
        searchCancelWatchdogJob?.cancel()
        searchCancelWatchdogJob = null
        activeSearchRequestId = null
        if (_indexingState.value.isRunning) {
            if (_indexingState.value.isCancelling) {
                _indexingState.value = IndexingState(
                    isRunning = false,
                    isCancelling = false,
                    phase = IndexingPhase.CANCELLED,
                    currentDetail = "Indexing stopped. Models unloaded.",
                )
            } else {
                _indexingState.value = _indexingState.value.copy(
                    isRunning = false,
                    isCancelling = false,
                    phase = IndexingPhase.ERROR,
                    lastError = reason,
                )
            }
        }
        val err = IllegalStateException(reason)
        pendingSearches.keys.toList().forEach { id ->
            pendingSearches.remove(id)?.completeExceptionally(err)
            searchProgressCallbacks.remove(id)
        }
        pendingInspections.keys.toList().forEach { id ->
            pendingInspections.remove(id)?.completeExceptionally(err)
        }
        pendingShutdownAcks.keys.toList().forEach { id ->
            pendingShutdownAcks.remove(id)?.complete(Unit)
        }
    }

    companion object {
        private const val TAG = "AiWorkerClient"
        private const val POST_INDEX_SHUTDOWN_DELAY_MS = 1_500L
        private const val SHUTDOWN_ACK_TIMEOUT_MS = 5_000L
        /** Keeps the last search/chat model warm in `:ai` for follow-ups while the app is open. */
        private const val SEARCH_KEEP_ALIVE_MS = 90_000L
    }
}
