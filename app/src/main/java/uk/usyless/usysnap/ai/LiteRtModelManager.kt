package uk.usyless.usysnap.ai

import android.content.Context
import android.util.Log
import uk.usyless.usysnap.BuildConfig
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.usyless.usysnap.data.AcceleratorBackend
import java.io.File
import kotlin.math.sqrt

enum class LoadedModelKind {
    NONE,
    GEMMA_LLM,
    EMBEDDING_GEMMA,
    PARAKEET_ASR,
}

data class ModelRuntimeStatus(
    val loadedModel: LoadedModelKind = LoadedModelKind.NONE,
    val activeBackend: AcceleratorBackend? = null,
    val busyReason: String? = null,
)

/**
 * Single-owner, strictly serialized LiteRT-LM runtime coordinator.
 *
 * Guarantees:
 * 1. **Zero parallel inference**: Every LLM and embedding operation acquires [inferenceMutex].
 * 2. **Strict RAM budget**: Gemma 4 E4B and EmbeddingGemma 2 are NEVER loaded simultaneously.
 *    Loading one explicitly closes and releases the other first.
 * 3. **Zero idle footprint**: Callers invoke [unloadAll] as soon as a batch or query finishes.
 */
class LiteRtModelManager(private val context: Context) {

    private val inferenceMutex = Mutex()

    private val _runtimeStatus = MutableStateFlow(ModelRuntimeStatus())
    val runtimeStatus: StateFlow<ModelRuntimeStatus> = _runtimeStatus.asStateFlow()

    @Volatile
    private var llmEngine: Engine? = null
    private var loadedLlmKey: String? = null
    private var loadedLlmSpeculativeConfig: SpeculativeDecodingConfig? = null
    private var loadedLlmMaxTokens: Int = DEFAULT_TEXT_MAX_TOKENS

    @Volatile
    private var activeConversation: Conversation? = null

    private val warmChatLock = Any()
    private var warmChatSessionId: String? = null
    private var warmChatConversation: Conversation? = null
    private var warmChatItemIndexToId: MutableMap<Int, String> = LinkedHashMap()

    private var embeddingEngine: EmbeddingEngine? = null
    private var loadedEmbeddingKey: String? = null
    private var loadedEmbeddingSupportsVision: Boolean = false
    private var loadedEmbeddingVisionTokens: Int? = null

    @Volatile
    private var parakeetEngine: ParakeetAsrEngine? = null
    private var loadedParakeetKey: String? = null

    init {
        enableBenchmarkFlag()
    }

    @OptIn(ExperimentalApi::class)
    private fun enableBenchmarkFlag() {
        if (!BuildConfig.DEBUG) return
        try {
            ExperimentalFlags.enableBenchmark = true
        } catch (_: Throwable) {}
    }

    private val cacheRootDir: File
        get() = File(context.cacheDir, "litert_lm_cache").apply { mkdirs() }

    /**
     * Returns true when Gemma 4 E4B is already warm in memory with a live KV-cached conversation
     * for [sessionId], enabling near-instant follow-ups without unloading/reloading models.
     */
    fun hasWarmChatSession(sessionId: String): Boolean {
        val engine = llmEngine ?: return false
        val conv = synchronized(warmChatLock) {
            if (warmChatSessionId == sessionId) warmChatConversation else null
        } ?: return false
        return engine.isInitialized() && conv.isAlive
    }

    fun warmChatItemMapping(sessionId: String): Map<Int, String> = synchronized(warmChatLock) {
        if (warmChatSessionId == sessionId) {
            HashMap(warmChatItemIndexToId)
        } else {
            emptyMap()
        }
    }

    fun registerWarmChatItems(sessionId: String, indexToItemId: Map<Int, String>) {
        synchronized(warmChatLock) {
            if (warmChatSessionId == sessionId) {
                warmChatItemIndexToId.putAll(indexToItemId)
            }
        }
    }

    /**
     * Runs a serialized block with Gemma 4 E4B loaded (and EmbeddingGemma 2 + Parakeet TDT
     * guaranteed unloaded). Only initializes the vision sub-model when [requireVision] is true;
     * voice transcription is handled exclusively by Parakeet TDT, so Gemma 4 never loads audio.
     * Automatically unloads Gemma 4 afterward when [unloadAfter] is true.
     */
    suspend fun <T> withGemmaLlm(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
        reason: String,
        requireVision: Boolean = false,
        maxNumTokens: Int = DEFAULT_TEXT_MAX_TOKENS,
        unloadAfter: Boolean = false,
        block: suspend (GemmaSessionRunner) -> T,
    ): T = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            _runtimeStatus.value = ModelRuntimeStatus(
                loadedModel = LoadedModelKind.GEMMA_LLM,
                activeBackend = preferredBackend,
                busyReason = reason,
            )
            try {
                val engine = ensureLlmLoadedLocked(
                    modelPath = modelPath,
                    preferredBackend = preferredBackend,
                    requireVision = requireVision,
                    maxNumTokens = maxNumTokens,
                )
                val runner = GemmaSessionRunner(
                    engine = engine,
                    maxNumTokens = loadedLlmMaxTokens,
                    speculativeDecodingConfig = loadedLlmSpeculativeConfig,
                    onActiveConversation = { conv -> activeConversation = conv },
                    getWarmConversation = { sid ->
                        synchronized(warmChatLock) {
                            if (warmChatSessionId == sid && warmChatConversation?.isAlive == true) {
                                warmChatConversation
                            } else {
                                null
                            }
                        }
                    },
                    setWarmConversation = { sid, conv ->
                        val toClose = synchronized(warmChatLock) {
                            val previous = if (warmChatConversation !== conv) warmChatConversation else null
                            if (warmChatConversation !== conv || warmChatSessionId != sid) {
                                warmChatItemIndexToId.clear()
                            }
                            warmChatSessionId = if (conv != null) sid else null
                            warmChatConversation = conv
                            previous
                        }
                        if (toClose != null) {
                            try { toClose.close() } catch (_: Throwable) {}
                        }
                    },
                    clearWarmConversation = {
                        closeWarmChatLocked()
                    },
                )
                block(runner)
            } finally {
                if (unloadAfter) {
                    unloadAllLocked()
                } else {
                    _runtimeStatus.value = ModelRuntimeStatus(
                        loadedModel = if (llmEngine != null) LoadedModelKind.GEMMA_LLM else LoadedModelKind.NONE,
                        activeBackend = if (llmEngine != null) preferredBackend else null,
                        busyReason = null,
                    )
                }
            }
        }
    }

    /**
     * Runs a serialized block with EmbeddingGemma 2 loaded (and Gemma 4 E4B guaranteed unloaded).
     * Pass [requireVision] = false for text-only search queries so the SigLIP vision encoder
     * is skipped for faster startup and lower GPU RAM.
     * Automatically unloads EmbeddingGemma 2 afterward when [unloadAfter] is true.
     */
    suspend fun <T> withEmbeddingModel(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
        reason: String,
        requireVision: Boolean = false,
        unloadAfter: Boolean = false,
        block: suspend (EmbeddingRunner) -> T,
    ): T = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            _runtimeStatus.value = ModelRuntimeStatus(
                loadedModel = LoadedModelKind.EMBEDDING_GEMMA,
                activeBackend = preferredBackend,
                busyReason = reason,
            )
            try {
                val engine = ensureEmbeddingLoadedLocked(
                    modelPath = modelPath,
                    preferredBackend = preferredBackend,
                    requireVision = requireVision,
                )
                val runner = EmbeddingRunner(
                    engine = engine,
                    supportsVision = loadedEmbeddingSupportsVision,
                    visionTokensPerImage = loadedEmbeddingVisionTokens,
                )
                block(runner)
            } finally {
                if (unloadAfter) {
                    unloadAllLocked()
                } else {
                    _runtimeStatus.value = ModelRuntimeStatus(
                        loadedModel = if (embeddingEngine != null) LoadedModelKind.EMBEDDING_GEMMA else LoadedModelKind.NONE,
                        activeBackend = if (embeddingEngine != null) preferredBackend else null,
                        busyReason = null,
                    )
                }
            }
        }
    }

    /**
     * Runs a serialized block with Parakeet TDT 0.6B v3 loaded (and Gemma 4 E4B + EmbeddingGemma 2
     * guaranteed unloaded). Automatically unloads Parakeet afterward when [unloadAfter] is true.
     */
    suspend fun <T> withParakeetAsr(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
        reason: String,
        unloadAfter: Boolean = true,
        block: suspend (ParakeetAsrEngine) -> T,
    ): T = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            _runtimeStatus.value = ModelRuntimeStatus(
                loadedModel = LoadedModelKind.PARAKEET_ASR,
                activeBackend = preferredBackend,
                busyReason = reason,
            )
            try {
                val engine = ensureParakeetLoadedLocked(
                    modelPath = modelPath,
                    preferredBackend = preferredBackend,
                )
                block(engine)
            } finally {
                if (unloadAfter) {
                    unloadAllLocked()
                } else {
                    _runtimeStatus.value = ModelRuntimeStatus(
                        loadedModel = if (parakeetEngine != null) LoadedModelKind.PARAKEET_ASR else LoadedModelKind.NONE,
                        activeBackend = if (parakeetEngine != null) preferredBackend else null,
                        busyReason = null,
                    )
                }
            }
        }
    }

    /**
     * Interrupts any in-flight Gemma 4 or Parakeet TDT native inference immediately so cancellation
     * does not wait for the full decode loop to finish.
     */
    fun cancelActiveInference() {
        parakeetEngine?.let { engine ->
            Log.i(TAG, "Interrupting active Parakeet TDT transcription")
            try {
                engine.cancel()
            } catch (t: Throwable) {
                Log.w(TAG, "parakeet.cancel() threw", t)
            }
        }
        val conv = activeConversation ?: return
        Log.i(TAG, "Interrupting active Gemma 4 conversation via cancelProcess()")
        try {
            conv.cancelProcess()
        } catch (t: Throwable) {
            Log.w(TAG, "cancelProcess() threw", t)
        }
    }

    /**
     * Reads `.litertlm` metadata header to check whether the bundle declares vision input support
     * without initializing an [Engine] or [EmbeddingEngine].
     */
    fun modelSupportsVision(modelPath: String): Boolean {
        val file = File(modelPath)
        if (!file.exists() || !file.isFile) return false
        return runCatching {
            ModelInfo.from(modelPath).use { info ->
                info.inputModalities().vision
            }
        }.getOrDefault(false)
    }

    /**
     * Releases all loaded LiteRT-LM engines to free native RAM immediately.
     */
    suspend fun unloadAll() = withContext(Dispatchers.IO) {
        cancelActiveInference()
        inferenceMutex.withLock {
            unloadAllLocked()
        }
    }

    private fun ensureLlmLoadedLocked(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
        requireVision: Boolean,
        maxNumTokens: Int,
    ): Engine {
        // Strict invariant: NEVER have EmbeddingGemma or Parakeet loaded at the same time as Gemma 4
        closeEmbeddingLocked()
        closeParakeetLocked()

        val key = "$modelPath|${preferredBackend.name}|v=$requireVision|tok=$maxNumTokens"
        val existing = llmEngine
        if (existing != null && loadedLlmKey == key && existing.isInitialized()) {
            return existing
        }
        closeLlmLocked()

        val file = File(modelPath)
        require(file.exists() && file.isFile) { "Gemma 4 model file not found at $modelPath" }

        var supportsVision = false
        var supportsSpeculative = false
        var visionSupportedBackends: List<BackendType> = emptyList()
        try {
            ModelInfo.from(modelPath).use { info ->
                val mod = info.inputModalities()
                supportsVision = mod.vision
                supportsSpeculative = runCatching {
                    (info as? ModelInfo.Llm)?.hasSpeculativeDecodingSupport() == true
                }.getOrDefault(false)
                if (requireVision && supportsVision) {
                    visionSupportedBackends = runCatching { info.supportedBackends(Modality.VISION) }
                        .getOrDefault(emptyList())
                }
            }
        } catch (_: Throwable) {}

        val mainBackend = toLiteRtBackend(preferredBackend)
        val visionBackend = if (requireVision && supportsVision) {
            pickSubModalityBackend(
                preferred = preferredBackend,
                supported = visionSupportedBackends,
                defaultFallback = AcceleratorBackend.GPU,
            )
        } else {
            null
        }
        val speculativeConfig = if (supportsSpeculative) {
            SpeculativeDecodingConfig(mode = SpeculativeDecodingMode.ADAPTIVE)
        } else {
            null
        }

        val cacheDir = File(cacheRootDir, "llm").apply { mkdirs() }.absolutePath
        val initStartMs = System.currentTimeMillis()
        Log.i(
            TAG,
            "Initializing Gemma 4 LLM: main=${mainBackend.name} vision=${visionBackend?.name} " +
                "maxTokens=$maxNumTokens speculative=$supportsSpeculative",
        )

        val config = EngineConfig(
            modelPath = modelPath,
            backend = mainBackend,
            visionBackend = visionBackend,
            audioBackend = null,
            maxNumTokens = maxNumTokens,
            maxNumImages = if (visionBackend != null) 1 else null,
            cacheDir = cacheDir,
            speculativeDecodingConfig = speculativeConfig,
        )

        val engine = Engine(config)
        try {
            engine.initialize()
        } catch (t: Throwable) {
            try { engine.close() } catch (_: Throwable) {}
            throw t
        }
        Log.i(TAG, "Gemma 4 LLM initialized in ${System.currentTimeMillis() - initStartMs} ms")
        llmEngine = engine
        loadedLlmKey = key
        loadedLlmSpeculativeConfig = speculativeConfig
        loadedLlmMaxTokens = maxNumTokens
        return engine
    }

    private fun ensureEmbeddingLoadedLocked(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
        requireVision: Boolean,
    ): EmbeddingEngine {
        // Strict invariant: NEVER have Gemma 4 or Parakeet loaded at the same time as EmbeddingGemma 2
        closeLlmLocked()
        closeParakeetLocked()

        val key = "$modelPath|${preferredBackend.name}|v=$requireVision"
        val existing = embeddingEngine
        if (existing != null && loadedEmbeddingKey == key && existing.isInitialized()) {
            return existing
        }
        closeEmbeddingLocked()

        val file = File(modelPath)
        require(file.exists() && file.isFile) { "EmbeddingGemma 2 model file not found at $modelPath" }

        var modelHasVision = false
        var visionSupportedBackends: List<BackendType> = emptyList()
        var visionBudgets = IntArray(0)
        var maxVisionBudget = 0
        if (requireVision) {
            try {
                ModelInfo.from(modelPath).use { info ->
                    modelHasVision = info.inputModalities().vision
                    if (modelHasVision) {
                        visionSupportedBackends = runCatching { info.supportedBackends(Modality.VISION) }
                            .getOrDefault(emptyList())
                        visionBudgets = runCatching { info.visionSignatureSelection() ?: IntArray(0) }
                            .getOrDefault(IntArray(0))
                        maxVisionBudget = runCatching { info.maxVisionTokenBudget() }
                            .getOrDefault(0)
                    }
                }
            } catch (_: Throwable) {}
        }

        val enableVision = requireVision && modelHasVision
        val backend = toLiteRtBackend(preferredBackend)
        val visionBackend = if (enableVision) {
            pickSubModalityBackend(
                preferred = preferredBackend,
                supported = visionSupportedBackends,
                defaultFallback = AcceleratorBackend.GPU,
            )
        } else {
            null
        }
        val resolvedVisionTokens = resolveVisionTokensPerImage(
            supportsVision = enableVision,
            availableBudgets = visionBudgets,
            maxBudget = maxVisionBudget,
        )
        val cacheDir = File(cacheRootDir, "embed").apply { mkdirs() }.absolutePath
        val initStartMs = System.currentTimeMillis()
        Log.i(
            TAG,
            "Initializing EmbeddingGemma 2: backend=${backend.name} vision=${visionBackend?.name} " +
                "visionTokens=$resolvedVisionTokens (supported=${visionBudgets.contentToString()} max=$maxVisionBudget)",
        )

        val config = EmbeddingEngineConfig(
            modelPath = modelPath,
            backend = backend,
            visionBackend = visionBackend,
            cacheDir = cacheDir,
            visionTokensPerImage = resolvedVisionTokens,
        )
        val engine = EmbeddingEngine(config)
        try {
            engine.initialize()
        } catch (t: Throwable) {
            try { engine.close() } catch (_: Throwable) {}
            throw t
        }
        Log.i(TAG, "EmbeddingGemma 2 initialized in ${System.currentTimeMillis() - initStartMs} ms")
        embeddingEngine = engine
        loadedEmbeddingKey = key
        loadedEmbeddingSupportsVision = enableVision
        loadedEmbeddingVisionTokens = resolvedVisionTokens
        return engine
    }

    private fun pickSubModalityBackend(
        preferred: AcceleratorBackend,
        supported: List<BackendType>,
        defaultFallback: AcceleratorBackend,
    ): Backend {
        if (supported.isEmpty()) return toLiteRtBackend(defaultFallback)
        val preferredType = when (preferred) {
            AcceleratorBackend.GPU -> BackendType.GPU
            AcceleratorBackend.CPU -> BackendType.CPU
            AcceleratorBackend.NPU -> BackendType.NPU
        }
        if (preferredType in supported) return toLiteRtBackend(preferred)
        if (BackendType.GPU in supported && defaultFallback == AcceleratorBackend.GPU) return Backend.GPU()
        if (BackendType.CPU in supported) return toLiteRtBackend(AcceleratorBackend.CPU)
        return when (supported.first()) {
            BackendType.GPU -> Backend.GPU()
            BackendType.NPU -> Backend.NPU(context.applicationInfo.nativeLibraryDir)
            BackendType.CPU -> toLiteRtBackend(AcceleratorBackend.CPU)
        }
    }

    private fun toLiteRtBackend(backend: AcceleratorBackend): Backend = when (backend) {
        AcceleratorBackend.GPU -> Backend.GPU()
        AcceleratorBackend.CPU -> Backend.CPU(threadCount = CPU_THREAD_COUNT)
        AcceleratorBackend.NPU -> Backend.NPU(context.applicationInfo.nativeLibraryDir)
    }

    private fun closeWarmChatLocked() {
        val toClose = synchronized(warmChatLock) {
            val prev = warmChatConversation
            warmChatConversation = null
            warmChatSessionId = null
            warmChatItemIndexToId.clear()
            prev
        }
        toClose?.let {
            try { it.close() } catch (_: Throwable) {}
        }
    }

    private fun closeLlmLocked() {
        closeWarmChatLocked()
        llmEngine?.let {
            Log.i(TAG, "Unloading Gemma 4 LLM engine")
            try { it.close() } catch (_: Throwable) {}
        }
        llmEngine = null
        loadedLlmKey = null
        loadedLlmSpeculativeConfig = null
    }

    private fun closeEmbeddingLocked() {
        embeddingEngine?.let {
            Log.i(TAG, "Unloading EmbeddingGemma 2 engine")
            try { it.close() } catch (_: Throwable) {}
        }
        embeddingEngine = null
        loadedEmbeddingKey = null
        loadedEmbeddingSupportsVision = false
        loadedEmbeddingVisionTokens = null
    }

    private fun ensureParakeetLoadedLocked(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
    ): ParakeetAsrEngine {
        // Strict invariant: NEVER have Gemma 4 or EmbeddingGemma loaded at the same time as Parakeet
        closeLlmLocked()
        closeEmbeddingLocked()

        val key = "$modelPath|${preferredBackend.name}"
        val existing = parakeetEngine
        if (existing != null && loadedParakeetKey == key) {
            return existing
        }
        closeParakeetLocked()

        val engine = ParakeetAsrEngine(
            context = context,
            modelPath = modelPath,
            backend = preferredBackend,
        )
        parakeetEngine = engine
        loadedParakeetKey = key
        return engine
    }

    private fun closeParakeetLocked() {
        parakeetEngine?.let {
            Log.i(TAG, "Unloading Parakeet TDT ASR engine")
            try { it.close() } catch (_: Throwable) {}
        }
        parakeetEngine = null
        loadedParakeetKey = null
    }

    private fun unloadAllLocked() {
        closeLlmLocked()
        closeEmbeddingLocked()
        closeParakeetLocked()
        _runtimeStatus.value = ModelRuntimeStatus(
            loadedModel = LoadedModelKind.NONE,
            activeBackend = null,
            busyReason = null,
        )
    }

    companion object {
        private const val TAG = "LiteRtModelManager"
        /** Explicit CPU thread count for LiteRT-LM (`Backend.CPU`) to improve Gemma 4 CPU throughput. */
        const val CPU_THREAD_COUNT = 6
        /**
         * Keep a single uniform `maxNumTokens` across indexing, Insights, and Mind Space chat so
         * LiteRT-LM's OpenCL GPU delegate always hits the same on-disk compiled shader cache
         * (~6.6s init) instead of triggering a ~40s recompilation when KV-cache shapes change.
         */
        const val UNIFIED_MAX_TOKENS = 3072
        const val INSIGHTS_MAX_TOKENS = UNIFIED_MAX_TOKENS
        const val DEFAULT_TEXT_MAX_TOKENS = UNIFIED_MAX_TOKENS
        const val CHAT_MAX_TOKENS = UNIFIED_MAX_TOKENS
        const val MULTIMODAL_MAX_TOKENS = UNIFIED_MAX_TOKENS
        /** Reserve enough headroom for a follow-up question + structured JSON answer before flagging context full. */
        const val CHAT_CONTEXT_RESERVE_TOKENS = 576

        /**
         * Generous per-call output token budgets (within [UNIFIED_MAX_TOKENS] = 3072).
         * Quantized NPU builds may occasionally emit a hidden `<|thought|>` block even when
         * thinking is disabled, and LiteRT-LM's `maxOutputToken` counts both thought and visible
         * tokens combined. Because generation still stops immediately on `<turn|>` when no
         * thought block is emitted, these higher caps prevent mid-JSON truncation with zero
         * overhead on non-thinking turns.
         */
        const val ASR_MAX_OUTPUT_TOKENS = 1024
        const val METADATA_MAX_OUTPUT_TOKENS = 1024
        const val VISION_MAX_OUTPUT_TOKENS = 1536
        const val SUGGESTIONS_MAX_OUTPUT_TOKENS = 1280
        const val CHAT_MAX_OUTPUT_TOKENS = 1024

        /**
         * Chooses the best supported vision token budget from the model's compiled signatures
         * without ever exceeding the bundle's maximum capacity (e.g., 140 on mobile 440M bundles,
         * 280 on larger bundles).
         */
        internal fun resolveVisionTokensPerImage(
            supportsVision: Boolean,
            availableBudgets: IntArray,
            maxBudget: Int,
            preferredTarget: Int = EmbeddingRunner.PREFERRED_VISION_TOKENS_PER_IMAGE,
        ): Int? {
            if (!supportsVision) return null
            val positive = availableBudgets.filter { it > 0 }
            if (positive.isNotEmpty()) {
                return positive.filter { it <= preferredTarget }.maxOrNull() ?: positive.min()
            }
            if (maxBudget > 0) {
                return minOf(preferredTarget, maxBudget)
            }
            return null
        }
    }
}

data class ChatGenerationResult(
    val text: String,
    val usedWarmKv: Boolean,
    val tokenCount: Int,
    val maxNumTokens: Int,
    val contextLimitReached: Boolean,
    val abortedBeforeSend: Boolean,
)

class GemmaSessionRunner(
    private val engine: Engine,
    private val maxNumTokens: Int = LiteRtModelManager.DEFAULT_TEXT_MAX_TOKENS,
    private val speculativeDecodingConfig: SpeculativeDecodingConfig? = null,
    private val onActiveConversation: (Conversation?) -> Unit = {},
    private val getWarmConversation: (String) -> Conversation? = { null },
    private val setWarmConversation: (String?, Conversation?) -> Unit = { _, _ -> },
    private val clearWarmConversation: () -> Unit = {},
) {

    /**
     * Transcribes a <=30s 16 kHz mono WAV segment using the official Gemma 4 ASR prompt.
     *
     * Uses deterministic greedy decoding (`temperature = 0.0, topK = 1`) as the primary pass to
     * prevent random token sampling errors on soft or muffled phonemes. If a degenerate repetition
     * loop is detected, retries once with mild temperature (`0.25`) to break out of the loop and
     * sanitizes any remaining runaway repetitions.
     */
    fun transcribeAudioChunk(
        wavBytes: ByteArray,
        language: String = "English",
        maxOutputTokens: Int = LiteRtModelManager.ASR_MAX_OUTPUT_TOKENS,
    ): String {
        val prompt = officialTranscriptionPrompt(language)
        val primaryText = runAsrPass(
            wavBytes = wavBytes,
            prompt = prompt,
            samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
            maxOutputTokens = maxOutputTokens,
            benchLabel = "asr",
        )
        if (!TranscriptionSanitizer.hasDegenerateRepetition(primaryText)) {
            return primaryText
        }

        Log.w(
            "LiteRtModelManager",
            "ASR greedy pass produced degenerate repetition (${primaryText.length} chars); retrying with fallback temperature",
        )
        val retryText = runAsrPass(
            wavBytes = wavBytes,
            prompt = prompt,
            samplerConfig = SamplerConfig(topK = 32, topP = 0.92, temperature = 0.25),
            maxOutputTokens = maxOutputTokens,
            benchLabel = "asr_retry",
        )
        val chosen = when {
            retryText.isNotBlank() && !TranscriptionSanitizer.hasDegenerateRepetition(retryText) -> retryText
            retryText.isNotBlank() -> TranscriptionSanitizer.collapseRepetitionLoops(retryText)
            else -> TranscriptionSanitizer.collapseRepetitionLoops(primaryText)
        }
        return chosen
    }

    private fun runAsrPass(
        wavBytes: ByteArray,
        prompt: String,
        samplerConfig: SamplerConfig,
        maxOutputTokens: Int,
        benchLabel: String,
    ): String {
        val config = ConversationConfig(
            samplerConfig = samplerConfig,
            maxOutputToken = maxOutputTokens,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            speculativeDecodingConfig = speculativeDecodingConfig,
        )
        engine.createConversation(config).use { conversation ->
            onActiveConversation(conversation)
            try {
                val response = conversation.sendMessage(
                    Contents.of(
                        Content.AudioBytes(wavBytes),
                        Content.Text(prompt),
                    ),
                )
                logBenchmark(benchLabel, conversation)
                val text = response.extractPlainText()
                    .replace('\n', ' ')
                    .replace(Regex("\\s+"), " ")
                    .trim()
                logChannelDiagnostics(benchLabel, text, response, maxOutputTokens)
                return text
            } finally {
                onActiveConversation(null)
            }
        }
    }

    fun analyzeImage(
        imageBytes: ByteArray,
        prompt: String,
        systemInstruction: String? = null,
        maxOutputTokens: Int = LiteRtModelManager.VISION_MAX_OUTPUT_TOKENS,
        temperature: Double = 0.15,
    ): String {
        val config = ConversationConfig(
            systemInstruction = systemInstruction?.let { Contents.of(it) },
            samplerConfig = SamplerConfig(topK = 32, topP = 0.9, temperature = temperature),
            maxOutputToken = maxOutputTokens,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            speculativeDecodingConfig = speculativeDecodingConfig,
        )
        engine.createConversation(config).use { conversation ->
            onActiveConversation(conversation)
            try {
                val response = conversation.sendMessage(
                    Contents.of(
                        Content.ImageBytes(imageBytes),
                        Content.Text(prompt),
                    ),
                )
                logBenchmark("vision", conversation)
                val text = response.extractPlainText().trim()
                logChannelDiagnostics("vision", text, response, maxOutputTokens)
                return text
            } finally {
                onActiveConversation(null)
            }
        }
    }

    fun generateText(
        prompt: String,
        systemInstruction: String? = null,
        maxOutputTokens: Int = LiteRtModelManager.METADATA_MAX_OUTPUT_TOKENS,
        temperature: Double = 0.2,
        topK: Int = 40,
    ): String {
        val config = ConversationConfig(
            systemInstruction = systemInstruction?.let { Contents.of(it) },
            samplerConfig = SamplerConfig(topK = topK, topP = 0.9, temperature = temperature),
            maxOutputToken = maxOutputTokens,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            speculativeDecodingConfig = speculativeDecodingConfig,
        )
        engine.createConversation(config).use { conversation ->
            onActiveConversation(conversation)
            try {
                val response = conversation.sendMessage(prompt)
                logBenchmark("text", conversation)
                val text = response.extractPlainText().trim()
                logChannelDiagnostics("text", text, response, maxOutputTokens)
                return text
            } finally {
                onActiveConversation(null)
            }
        }
    }

    /**
     * Generates a response inside a persistent KV-cached [Conversation] keyed by [sessionId].
     * Reuses the warm KV cache for follow-up turns; when context approaches [maxNumTokens],
     * flags [ChatGenerationResult.contextLimitReached] so the UI prompts the user to start a new chat
     * instead of silently dropping earlier turns.
     */
    fun generateInChatSession(
        sessionId: String,
        prompt: String,
        systemInstruction: String,
        maxOutputTokens: Int = LiteRtModelManager.CHAT_MAX_OUTPUT_TOKENS,
        temperature: Double = 0.2,
        forceReset: Boolean = false,
    ): ChatGenerationResult {
        val existing = if (!forceReset) getWarmConversation(sessionId) else null
        val safeCeiling = (maxNumTokens - LiteRtModelManager.CHAT_CONTEXT_RESERVE_TOKENS).coerceAtLeast(512)
        val preflightReserve = minOf(maxOutputTokens, LiteRtModelManager.CHAT_CONTEXT_RESERVE_TOKENS)

        if (existing != null && existing.isAlive) {
            val currentTokens = runCatching { existing.getTokenCount() }.getOrDefault(0)
            val estPromptTokens = (prompt.length / 4).coerceAtLeast(1)
            if (currentTokens + estPromptTokens >= maxNumTokens - preflightReserve) {
                return ChatGenerationResult(
                    text = "",
                    usedWarmKv = true,
                    tokenCount = currentTokens,
                    maxNumTokens = maxNumTokens,
                    contextLimitReached = true,
                    abortedBeforeSend = true,
                )
            }
        }

        val canReuse = existing != null && existing.isAlive
        val conversation = if (canReuse) {
            existing
        } else {
            // Release any prior warm conversation KV cache BEFORE allocating the new 3072-token KV cache
            clearWarmConversation()
            val config = ConversationConfig(
                systemInstruction = Contents.of(systemInstruction),
                samplerConfig = SamplerConfig(topK = 40, topP = 0.9, temperature = temperature),
                maxOutputToken = maxOutputTokens,
                thinkingConfig = ThinkingConfig(enableThinking = false),
                speculativeDecodingConfig = speculativeDecodingConfig,
            )
            val created = engine.createConversation(config)
            setWarmConversation(sessionId, created)
            created
        }

        onActiveConversation(conversation)
        return try {
            val response = conversation.sendMessage(prompt)
            val label = if (canReuse) "chat_followup_kv" else "chat_fresh"
            logBenchmark(label, conversation)
            val text = response.extractPlainText().trim()
            logChannelDiagnostics(label, text, response, maxOutputTokens)
            val postTokens = runCatching { conversation.getTokenCount() }.getOrDefault(0)
            ChatGenerationResult(
                text = text,
                usedWarmKv = canReuse,
                tokenCount = postTokens,
                maxNumTokens = maxNumTokens,
                contextLimitReached = postTokens >= safeCeiling,
                abortedBeforeSend = false,
            )
        } catch (t: Throwable) {
            if (isContextLimitError(t)) {
                val postTokens = runCatching { conversation.getTokenCount() }.getOrDefault(maxNumTokens)
                clearWarmConversation()
                return ChatGenerationResult(
                    text = "",
                    usedWarmKv = canReuse,
                    tokenCount = postTokens,
                    maxNumTokens = maxNumTokens,
                    contextLimitReached = true,
                    abortedBeforeSend = true,
                )
            }
            // Reset warm conversation if cancelled or errored so KV state is never half-written
            clearWarmConversation()
            throw t
        } finally {
            onActiveConversation(null)
        }
    }

    private fun logChannelDiagnostics(
        label: String,
        visibleText: String,
        response: com.google.ai.edge.litertlm.Message,
        maxOutputTokens: Int,
    ) {
        val thoughtLen = runCatching { response.channels["thought"]?.length ?: 0 }.getOrDefault(0)
        if (thoughtLen > 0 || visibleText.isEmpty()) {
            Log.i(
                "LiteRtModelManager",
                "Gen[$label]: textLen=${visibleText.length}, thoughtLen=$thoughtLen, maxOut=$maxOutputTokens",
            )
        }
    }

    @OptIn(ExperimentalApi::class)
    private fun logBenchmark(label: String, conversation: Conversation) {
        if (!BuildConfig.DEBUG) return
        try {
            val b = conversation.getBenchmarkInfo()
            Log.i(
                "LiteRtModelManager",
                "Bench[$label]: ttft=%.2fs prefill=%d tok (%.1f tok/s) decode=%d tok (%.1f tok/s) ctx=%d/%d".format(
                    b.timeToFirstTokenInSecond,
                    b.lastPrefillTokenCount,
                    b.lastPrefillTokensPerSecond,
                    b.lastDecodeTokenCount,
                    b.lastDecodeTokensPerSecond,
                    conversation.getTokenCount(),
                    b.maxNumTokens,
                ),
            )
        } catch (_: Throwable) {}
    }

    private fun com.google.ai.edge.litertlm.Message.extractPlainText(): String {
        return contents.contents
            .filterIsInstance<Content.Text>()
            .joinToString("") { it.text }
    }

    companion object {
        internal fun isContextLimitError(throwable: Throwable?): Boolean {
            var cur = throwable
            var depth = 0
            while (cur != null && depth < 5) {
                if (isContextLimitError(cur.message)) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun isContextLimitError(message: String?): Boolean {
            val msg = message?.lowercase() ?: return false
            if (msg.contains("cl_invalid") ||
                msg.contains("opencl") ||
                msg.contains("egl") ||
                msg.contains("buffer size") ||
                msg.contains("allocation limit")
            ) {
                return false
            }
            return msg.contains("max_num_tokens") ||
                msg.contains("max_num_patches") ||
                msg.contains("max sequence length") ||
                msg.contains("context length") ||
                msg.contains("context window") ||
                msg.contains("context limit") ||
                msg.contains("context size") ||
                msg.contains("context is full") ||
                msg.contains("cache capacity") ||
                msg.contains("token limit") ||
                msg.contains("vision_tokens_per_image") ||
                (msg.contains("vision tokens") && msg.contains("exceed")) ||
                msg.contains("exceeds max") ||
                msg.contains("kv cache")
        }

        fun officialTranscriptionPrompt(language: String = "English"): String =
            """
            Transcribe the following speech segment in $language into $language text. Follow these specific instructions for formatting the answer:
            * Only output the transcription, with no newlines.
            * When transcribing numbers, write the digits, i.e. write 1.7 and not one point seven, and write 3 instead of three.
            """.trimIndent()
    }
}

class EmbeddingRunner(
    private val engine: EmbeddingEngine,
    val supportsVision: Boolean = false,
    val visionTokensPerImage: Int? = null,
) {

    fun embedDocument(title: String?, content: String): FloatArray {
        val safeTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: "none"
        val formatted = "title: $safeTitle | text: ${content.trim()}"
        return embedRaw(listOf(InputData.Text(formatted)))
    }

    fun embedDocumentsBatch(title: String?, contents: List<String>): List<FloatArray> {
        if (contents.isEmpty()) return emptyList()
        if (contents.size == 1) return listOf(embedDocument(title, contents.first()))
        val safeTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: "none"
        val inputs = contents.map { chunk ->
            listOf(InputData.Text("title: $safeTitle | text: ${chunk.trim()}"))
        }
        val batched = runCatching {
            val responses = engine.computeEmbeddingBatch(
                inputs,
                EmbeddingOptions(
                    normalize = true,
                    outputSize = MRL_EMBEDDING_DIM,
                ),
            )
            if (responses.size == contents.size) {
                responses.map { truncateAndL2Normalize(it.embedding, MRL_EMBEDDING_DIM) }
            } else {
                null
            }
        }.getOrNull()
        return batched ?: contents.map { embedDocument(title, it) }
    }

    fun embedQuery(query: String): FloatArray {
        val formatted = "task: search result | query: ${query.trim()}"
        return embedRaw(listOf(InputData.Text(formatted)))
    }

    /**
     * Directly embeds an image (e.g. screenshot JPEG bytes) into the shared multimodal vector space.
     * Per EmbeddingGemma 2 guidelines, non-text inputs take NO task prefix.
     */
    fun embedImage(imageBytes: ByteArray): FloatArray {
        require(supportsVision) { "Loaded EmbeddingGemma 2 model does not support vision inputs." }
        return embedRaw(
            inputs = listOf(InputData.Image(imageBytes)),
            visionTokensPerImage = visionTokensPerImage,
        )
    }

    private fun embedRaw(
        inputs: List<InputData>,
        visionTokensPerImage: Int? = null,
    ): FloatArray {
        val response = engine.computeEmbedding(
            inputs,
            EmbeddingOptions(
                normalize = true,
                outputSize = MRL_EMBEDDING_DIM,
                visionTokensPerImage = visionTokensPerImage,
            ),
        )
        return truncateAndL2Normalize(response.embedding, MRL_EMBEDDING_DIM)
    }

    companion object {
        /**
         * Matryoshka Representation Learning (MRL) truncation dimension for EmbeddingGemma 2.
         * Cuts vector storage and cosine scan memory by 3x (768d -> 256d) with minimal quality loss.
         */
        const val MRL_EMBEDDING_DIM = 256

        /**
         * Preferred soft vision token budget ceiling; automatically clamped to each model's
         * compiled signature limit (e.g., 140 on mobile 440M bundles, 280 when supported).
         */
        const val PREFERRED_VISION_TOKENS_PER_IMAGE = 280

        fun truncateAndL2Normalize(vector: FloatArray, targetDim: Int = MRL_EMBEDDING_DIM): FloatArray {
            if (vector.isEmpty()) return vector
            val sliced = if (targetDim > 0 && vector.size > targetDim) {
                vector.copyOf(targetDim)
            } else {
                vector
            }
            return l2Normalize(sliced)
        }

        fun l2Normalize(vector: FloatArray): FloatArray {
            if (vector.isEmpty()) return vector
            var sumSq = 0.0
            for (v in vector) {
                if (!v.isFinite()) return FloatArray(vector.size)
                sumSq += (v * v).toDouble()
            }
            if (!sumSq.isFinite() || sumSq <= 1e-12) return vector
            val norm = sqrt(sumSq).toFloat()
            if (!norm.isFinite() || norm <= 0f) return FloatArray(vector.size)
            return FloatArray(vector.size) { i -> vector[i] / norm }
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            val len = minOf(a.size, b.size)
            if (len == 0) return 0f
            var dot = 0.0
            for (i in 0 until len) {
                val prod = (a[i] * b[i]).toDouble()
                if (!prod.isFinite()) return 0f
                dot += prod
            }
            return if (dot.isFinite()) dot.toFloat() else 0f
        }
    }
}
