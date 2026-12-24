package uk.usyless.usysnap.ai

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import uk.usyless.usysnap.data.TimelineDatabase
import uk.usyless.usysnap.data.TimelineRepository
import java.io.File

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

    @Volatile
    private var activeReplyTo: Messenger? = null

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

                AiWorkerProtocol.MSG_INSPECT_MODEL -> {
                    if (payloadJson != null) handleInspectModel(payloadJson, requestId, reply)
                }

                AiWorkerProtocol.MSG_SHUTDOWN -> {
                    handleShutdown()
                }
            }
        }
    }

    private val serviceMessenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Starting isolated :ai worker process (pid=${Process.myPid()})")
        database = TimelineDatabase(this)
        repository = TimelineRepository(this, database)
        modelStorage = ModelStorageManager(this)
        modelManager = LiteRtModelManager(this)
        indexer = TimelineIndexer(this, repository, modelManager)
        searchEngine = TimelineSearchEngine(repository, modelManager)

        indexObserverJob = serviceScope.launch {
            indexer.state.collect { state ->
                sendToClient(
                    what = AiWorkerProtocol.MSG_INDEX_STATE,
                    payloadJson = json.encodeToString(IndexingStatePayload.from(state)),
                )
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
                if (initialized) {
                    sendToClient(what = AiWorkerProtocol.MSG_TIMELINE_UPDATED, payloadJson = null)
                }
                initialized = true
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = serviceMessenger.binder

    private fun handleStartIndexing(payloadJson: String) {
        serviceScope.launch {
            try {
                val req = json.decodeFromString<StartIndexingPayload>(payloadJson)
                // Always reload latest SQLite rows written by the main process
                repository.load()
                indexer.startIndexing(
                    settings = req.settings.toAppSettings(),
                    forceSuggestionsRefresh = req.forceSuggestionsRefresh,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Failed starting indexing in :ai", t)
                sendToClient(
                    what = AiWorkerProtocol.MSG_WORKER_ERROR,
                    payloadJson = t.message ?: t.javaClass.simpleName,
                )
            }
        }
    }

    private fun handleRunSearch(payloadJson: String, requestId: String?, replyTo: Messenger?) {
        serviceScope.launch {
            try {
                val req = json.decodeFromString<RunSearchPayload>(payloadJson)
                repository.load()
                val result = searchEngine.search(
                    rawQuery = req.query,
                    settings = req.settings.toAppSettings(),
                    modePreference = req.modePreference,
                    onProgress = { progressMsg ->
                        sendToMessenger(
                            target = replyTo ?: activeReplyTo,
                            what = AiWorkerProtocol.MSG_SEARCH_PROGRESS,
                            payloadJson = progressMsg,
                            requestId = requestId,
                        )
                    },
                )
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
                )
                sendToMessenger(
                    target = replyTo ?: activeReplyTo,
                    what = AiWorkerProtocol.MSG_SEARCH_RESULT,
                    payloadJson = json.encodeToString(wire),
                    requestId = requestId,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Search failed in :ai", t)
                sendToMessenger(
                    target = replyTo ?: activeReplyTo,
                    what = AiWorkerProtocol.MSG_WORKER_ERROR,
                    payloadJson = t.message ?: t.javaClass.simpleName,
                    requestId = requestId,
                )
            }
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

    private fun handleShutdown() {
        serviceScope.launch {
            Log.i(TAG, "Shutting down :ai process so Linux reclaims all native/GPU memory")
            try {
                indexer.stopIndexing()
                modelManager.unloadAll()
            } catch (_: Throwable) {}
            try { database.close() } catch (_: Throwable) {}
            stopSelf()
            delay(120L)
            Process.killProcess(Process.myPid())
        }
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
        } catch (_: Exception) {
            // Client disconnected
        }
    }

    override fun onDestroy() {
        indexObserverJob?.cancel()
        runtimeObserverJob?.cancel()
        itemsObserverJob?.cancel()
        serviceScope.cancel()
        try { database.close() } catch (_: Throwable) {}
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AiWorkerService"
    }
}
