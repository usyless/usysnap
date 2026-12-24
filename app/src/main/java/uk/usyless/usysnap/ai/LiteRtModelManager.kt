package uk.usyless.usysnap.ai

import android.content.Context
import android.util.Log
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

    private var llmEngine: Engine? = null
    private var loadedLlmKey: String? = null
    private var loadedLlmSpeculativeConfig: SpeculativeDecodingConfig? = null

    @Volatile
    private var activeConversation: Conversation? = null

    private var embeddingEngine: EmbeddingEngine? = null
    private var loadedEmbeddingKey: String? = null
    private var loadedEmbeddingSupportsVision: Boolean = false
    private var loadedEmbeddingVisionTokens: Int? = null

    private val cacheRootDir: File
        get() = File(context.cacheDir, "litert_lm_cache").apply { mkdirs() }

    /**
     * Runs a serialized block with Gemma 4 E4B loaded (and EmbeddingGemma 2 guaranteed unloaded).
     * Only initializes vision/audio sub-models when [requireVision] / [requireAudio] is true so
     * text-only runs (Insights, Mind Space Q&A) initialize significantly faster.
     * Automatically unloads Gemma 4 afterward when [unloadAfter] is true.
     */
    suspend fun <T> withGemmaLlm(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
        reason: String,
        requireVision: Boolean = false,
        requireAudio: Boolean = false,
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
                    requireAudio = requireAudio,
                    maxNumTokens = maxNumTokens,
                )
                val runner = GemmaSessionRunner(
                    engine = engine,
                    speculativeDecodingConfig = loadedLlmSpeculativeConfig,
                    onActiveConversation = { conv -> activeConversation = conv },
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
     * Automatically unloads EmbeddingGemma 2 afterward when [unloadAfter] is true.
     */
    suspend fun <T> withEmbeddingModel(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
        reason: String,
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
                val engine = ensureEmbeddingLoadedLocked(modelPath, preferredBackend)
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
     * Interrupts any in-flight Gemma 4 native generation immediately so cancellation does not
     * wait for the full maxOutputTokens decode loop to finish.
     */
    fun cancelActiveInference() {
        val conv = activeConversation ?: return
        Log.i(TAG, "Interrupting active Gemma 4 conversation via cancelProcess()")
        try {
            conv.cancelProcess()
        } catch (t: Throwable) {
            Log.w(TAG, "cancelProcess() threw", t)
        }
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
        requireAudio: Boolean,
        maxNumTokens: Int,
    ): Engine {
        // Strict invariant: NEVER have EmbeddingGemma loaded at the same time as Gemma 4
        closeEmbeddingLocked()

        val key = "$modelPath|${preferredBackend.name}|v=$requireVision|a=$requireAudio|tok=$maxNumTokens"
        val existing = llmEngine
        if (existing != null && loadedLlmKey == key && existing.isInitialized()) {
            return existing
        }
        closeLlmLocked()

        val file = File(modelPath)
        require(file.exists() && file.isFile) { "Gemma 4 model file not found at $modelPath" }

        var supportsVision = false
        var supportsAudio = false
        var supportsSpeculative = false
        var visionSupportedBackends: List<BackendType> = emptyList()
        var audioSupportedBackends: List<BackendType> = emptyList()
        try {
            ModelInfo.from(modelPath).use { info ->
                val mod = info.inputModalities()
                supportsVision = mod.vision
                supportsAudio = mod.audio
                supportsSpeculative = runCatching {
                    (info as? ModelInfo.Llm)?.hasSpeculativeDecodingSupport() == true
                }.getOrDefault(false)
                if (requireVision && supportsVision) {
                    visionSupportedBackends = runCatching { info.supportedBackends(Modality.VISION) }
                        .getOrDefault(emptyList())
                }
                if (requireAudio && supportsAudio) {
                    audioSupportedBackends = runCatching { info.supportedBackends(Modality.AUDIO) }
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
        val audioBackend = if (requireAudio && supportsAudio) {
            // Gemma 4 audio encoder runs on CPU in standard .litertlm bundles unless GPU/NPU is declared
            pickSubModalityBackend(
                preferred = preferredBackend,
                supported = audioSupportedBackends,
                defaultFallback = AcceleratorBackend.CPU,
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
                "audio=${audioBackend?.name} maxTokens=$maxNumTokens speculative=$supportsSpeculative",
        )

        val config = EngineConfig(
            modelPath = modelPath,
            backend = mainBackend,
            visionBackend = visionBackend,
            audioBackend = audioBackend,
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
        return engine
    }

    private fun ensureEmbeddingLoadedLocked(
        modelPath: String,
        preferredBackend: AcceleratorBackend,
    ): EmbeddingEngine {
        // Strict invariant: NEVER have Gemma 4 loaded at the same time as EmbeddingGemma 2
        closeLlmLocked()

        val key = "$modelPath|${preferredBackend.name}"
        val existing = embeddingEngine
        if (existing != null && loadedEmbeddingKey == key && existing.isInitialized()) {
            return existing
        }
        closeEmbeddingLocked()

        val file = File(modelPath)
        require(file.exists() && file.isFile) { "EmbeddingGemma 2 model file not found at $modelPath" }

        var supportsVision = false
        var visionSupportedBackends: List<BackendType> = emptyList()
        var visionBudgets = IntArray(0)
        var maxVisionBudget = 0
        try {
            ModelInfo.from(modelPath).use { info ->
                supportsVision = info.inputModalities().vision
                if (supportsVision) {
                    visionSupportedBackends = runCatching { info.supportedBackends(Modality.VISION) }
                        .getOrDefault(emptyList())
                    visionBudgets = runCatching { info.visionSignatureSelection() ?: IntArray(0) }
                        .getOrDefault(IntArray(0))
                    maxVisionBudget = runCatching { info.maxVisionTokenBudget() }
                        .getOrDefault(0)
                }
            }
        } catch (_: Throwable) {}

        val backend = toLiteRtBackend(preferredBackend)
        val visionBackend = if (supportsVision) {
            pickSubModalityBackend(
                preferred = preferredBackend,
                supported = visionSupportedBackends,
                defaultFallback = AcceleratorBackend.GPU,
            )
        } else {
            null
        }
        val resolvedVisionTokens = resolveVisionTokensPerImage(
            supportsVision = supportsVision,
            availableBudgets = visionBudgets,
            maxBudget = maxVisionBudget,
        )
        val cacheDir = File(cacheRootDir, "embed").apply { mkdirs() }.absolutePath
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
        embeddingEngine = engine
        loadedEmbeddingKey = key
        loadedEmbeddingSupportsVision = supportsVision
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
        if (BackendType.CPU in supported) return Backend.CPU()
        return when (supported.first()) {
            BackendType.GPU -> Backend.GPU()
            BackendType.NPU -> Backend.NPU(context.applicationInfo.nativeLibraryDir)
            BackendType.CPU -> Backend.CPU()
        }
    }

    private fun toLiteRtBackend(backend: AcceleratorBackend): Backend = when (backend) {
        AcceleratorBackend.GPU -> Backend.GPU()
        AcceleratorBackend.CPU -> Backend.CPU()
        AcceleratorBackend.NPU -> Backend.NPU(context.applicationInfo.nativeLibraryDir)
    }

    private fun closeLlmLocked() {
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

    private fun unloadAllLocked() {
        closeLlmLocked()
        closeEmbeddingLocked()
        _runtimeStatus.value = ModelRuntimeStatus(
            loadedModel = LoadedModelKind.NONE,
            activeBackend = null,
            busyReason = null,
        )
    }

    companion object {
        private const val TAG = "LiteRtModelManager"
        const val DEFAULT_TEXT_MAX_TOKENS = 2048
        const val MULTIMODAL_MAX_TOKENS = 3072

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

class GemmaSessionRunner(
    private val engine: Engine,
    private val speculativeDecodingConfig: SpeculativeDecodingConfig? = null,
    private val onActiveConversation: (Conversation?) -> Unit = {},
) {

    /**
     * Transcribes a <=30s 16 kHz mono WAV segment using the official Gemma 4 ASR prompt.
     */
    fun transcribeAudioChunk(wavBytes: ByteArray, language: String = "English"): String {
        val prompt = officialTranscriptionPrompt(language)
        val config = ConversationConfig(
            samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.05),
            maxOutputToken = 512,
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
                return response.extractPlainText()
                    .replace('\n', ' ')
                    .replace(Regex("\\s+"), " ")
                    .trim()
            } finally {
                onActiveConversation(null)
            }
        }
    }

    fun analyzeImage(
        imageBytes: ByteArray,
        prompt: String,
        systemInstruction: String? = null,
        maxOutputTokens: Int = 512,
    ): String {
        val config = ConversationConfig(
            systemInstruction = systemInstruction?.let { Contents.of(it) },
            samplerConfig = SamplerConfig(topK = 32, topP = 0.9, temperature = 0.15),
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
                return response.extractPlainText().trim()
            } finally {
                onActiveConversation(null)
            }
        }
    }

    fun generateText(
        prompt: String,
        systemInstruction: String? = null,
        maxOutputTokens: Int = 448,
        temperature: Double = 0.2,
    ): String {
        val config = ConversationConfig(
            systemInstruction = systemInstruction?.let { Contents.of(it) },
            samplerConfig = SamplerConfig(topK = 40, topP = 0.9, temperature = temperature),
            maxOutputToken = maxOutputTokens,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            speculativeDecodingConfig = speculativeDecodingConfig,
        )
        engine.createConversation(config).use { conversation ->
            onActiveConversation(conversation)
            try {
                val response = conversation.sendMessage(prompt)
                return response.extractPlainText().trim()
            } finally {
                onActiveConversation(null)
            }
        }
    }

    private fun com.google.ai.edge.litertlm.Message.extractPlainText(): String {
        return contents.contents
            .filterIsInstance<Content.Text>()
            .joinToString("") { it.text }
    }

    companion object {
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
                sumSq += (v * v).toDouble()
            }
            if (sumSq <= 1e-12) return vector
            val norm = sqrt(sumSq).toFloat()
            return FloatArray(vector.size) { i -> vector[i] / norm }
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            val len = minOf(a.size, b.size)
            if (len == 0) return 0f
            var dot = 0.0
            for (i in 0 until len) {
                dot += (a[i] * b[i]).toDouble()
            }
            return dot.toFloat()
        }
    }
}
