package uk.usyless.usysnap.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.ExtractedSignals
import uk.usyless.usysnap.data.ProcessingStatus
import uk.usyless.usysnap.data.SuggestionCategory
import uk.usyless.usysnap.data.TimelineChunk
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
import uk.usyless.usysnap.data.TimelineRepository
import uk.usyless.usysnap.data.TimelineSuggestion
import uk.usyless.usysnap.system.DateTimeHintParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class IndexingPhase(val label: String) {
    IDLE("Idle"),
    TRANSCRIBING_PARAKEET("Transcribing voice notes with Parakeet TDT"),
    EXTRACTING_GEMMA("Analyzing captures with Gemma 4"),
    EMBEDDING_VECTORS("Embedding timeline with EmbeddingGemma 2"),
    GENERATING_SUGGESTIONS("Refreshing Mind Space suggestions"),
    CANCELLING("Cancelling indexing…"),
    DONE("Index up to date"),
    CANCELLED("Indexing paused"),
    ERROR("Indexing stopped with error"),
}

data class IndexingState(
    val isRunning: Boolean = false,
    val isCancelling: Boolean = false,
    val phase: IndexingPhase = IndexingPhase.IDLE,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val currentDetail: String = "",
    val lastError: String? = null,
    val lastCompletedAtMs: Long = 0L,
) {
    val progress: Float
        get() = if (totalCount > 0) (completedCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f) else 0f
}

@Serializable
private data class VoiceExtractionDto(
    val title: String? = null,
    val summary: String? = null,
    val tags: List<String> = emptyList(),
    val actionItems: List<String> = emptyList(),
    val datesOrTimes: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val ideas: List<String> = emptyList(),
)

@Serializable
private data class ScreenshotExtractionDto(
    val title: String? = null,
    val extractedText: String? = null,
    val description: String? = null,
    val summary: String? = null,
    val tags: List<String> = emptyList(),
    val actionItems: List<String> = emptyList(),
    val datesOrTimes: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val ideas: List<String> = emptyList(),
) {
    fun hasUsableContent(): Boolean =
        !title.isNullOrBlank() ||
            !extractedText.isNullOrBlank() ||
            !description.isNullOrBlank() ||
            !summary.isNullOrBlank()

    fun hasSubstantialContent(): Boolean =
        !extractedText.isNullOrBlank() ||
            !description.isNullOrBlank() ||
            !summary.isNullOrBlank()
}

@Serializable
private data class SuggestionsWrapperDto(
    val suggestions: List<SuggestionItemDto> = emptyList(),
)

@Serializable
private data class SuggestionItemDto(
    val category: String = "NOTE",
    val title: String = "",
    val detail: String = "",
    val timeHint: String? = null,
    val locationHint: String? = null,
    val sources: List<Int> = emptyList(),
)

/**
 * Strictly manual, foreground-driven indexing pipeline.
 *
 * Never schedules background jobs or holds wake locks. Requires all three models (Parakeet TDT
 * 0.6B v3, Gemma 4 E4B, and a Text + Vision EmbeddingGemma 2 bundle) and runs in three serialized
 * single-model phases:
 * 1. Parakeet TDT 0.6B v3: transcribe unindexed voice notes (5 s sliding windows on NPU/CPU/GPU).
 * 2. Gemma 4 E4B (after unloading Parakeet): analyze transcripts, screenshots/photos, and text
 *    notes + refresh Mind Space suggestions (never initializes Gemma 4's audio encoder).
 * 3. EmbeddingGemma 2 (after unloading Gemma 4): embed text chunks + screenshot/photo pixels.
 */
class TimelineIndexer(
    private val context: Context,
    private val repository: TimelineRepository,
    private val modelManager: LiteRtModelManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val _state = MutableStateFlow(IndexingState())
    val state: StateFlow<IndexingState> = _state.asStateFlow()

    private val jobLock = Any()
    private var activeJob: Job? = null

    @Volatile
    private var cancelRequested: Boolean = false

    fun startIndexing(settings: AppSettings, forceSuggestionsRefresh: Boolean = false) {
        if (_state.value.isRunning) return

        val gemmaPath = settings.gemmaModelPath?.takeIf { File(it).exists() }
        val embedPath = settings.embeddingModelPath?.takeIf { File(it).exists() }
        val parakeetPath = settings.parakeetModelPath?.takeIf { File(it).exists() }

        val missing = buildList {
            if (gemmaPath == null) add("Gemma 4 E4B")
            if (embedPath == null) add("EmbeddingGemma 2 (Text + Vision)")
            if (parakeetPath == null) add("Parakeet TDT 0.6B v3")
        }
        if (missing.isNotEmpty()) {
            _state.value = IndexingState(
                isRunning = false,
                phase = IndexingPhase.ERROR,
                lastError = "Configure all required AI models in Settings first (missing: ${missing.joinToString(", ")}).",
            )
            return
        }

        cancelRequested = false
        _state.value = IndexingState(
            isRunning = true,
            isCancelling = false,
            phase = if (forceSuggestionsRefresh) IndexingPhase.GENERATING_SUGGESTIONS else IndexingPhase.TRANSCRIBING_PARAKEET,
            currentDetail = "Preparing timeline…",
        )
        synchronized(jobLock) {
            activeJob = scope.launch {
                runPipeline(
                    settings = settings,
                    gemmaPath = gemmaPath!!,
                    embedPath = embedPath!!,
                    parakeetPath = parakeetPath!!,
                    forceSuggestionsRefresh = forceSuggestionsRefresh,
                )
            }
        }
    }

    fun stopIndexing() {
        val job = synchronized(jobLock) {
            val runningJob = activeJob?.takeIf { it.isActive }
            if (!_state.value.isRunning && runningJob == null) {
                activeJob = null
                return
            }
            if (cancelRequested) return
            cancelRequested = true
            activeJob = null
            runningJob
        }

        // Immediately surface Cancelling state to BOTH the UI and the foreground notification
        _state.value = _state.value.copy(
            isRunning = true,
            isCancelling = true,
            phase = IndexingPhase.CANCELLING,
            currentDetail = "Stopping active model & freeing memory…",
        )

        // Interrupt any active LiteRT-LM native decode immediately (returns in ms instead of waiting)
        modelManager.cancelActiveInference()
        job?.cancel()

        scope.launch {
            try {
                job?.join()
            } catch (_: Throwable) {}
            modelManager.unloadAll()
            _state.value = IndexingState(
                isRunning = false,
                isCancelling = false,
                phase = IndexingPhase.CANCELLED,
                currentDetail = "Indexing stopped. Models unloaded.",
            )
        }
    }

    private suspend fun runPipeline(
        settings: AppSettings,
        gemmaPath: String,
        embedPath: String,
        parakeetPath: String,
        forceSuggestionsRefresh: Boolean,
    ) {
        val newlyExtractedIds = LinkedHashSet<String>()
        val failedAsrIds = HashSet<String>()
        try {
            // Enforce Text + Vision EmbeddingGemma 2 (reject legacy text-only bundles)
            if (!modelManager.modelSupportsVision(embedPath)) {
                _state.value = IndexingState(
                    isRunning = false,
                    isCancelling = false,
                    phase = IndexingPhase.ERROR,
                    currentDetail = "Incompatible embedding model",
                    lastError = "EmbeddingGemma 2 must support Text + Vision (text-only models are not allowed). Replace it in Settings.",
                )
                return
            }

            // Re-sync with SQLite, recover any rows interrupted by a prior force-stop/crash,
            // and prune any missing voice notes or system-deleted screenshots before indexing.
            repository.load(recoverInterrupted = true)
            val initialItems = repository.items.value
            val gemmaSig = settings.gemmaModelSignature.orEmpty()
            val embedSig = settings.embeddingModelSignature.orEmpty()
            val parakeetSig = settings.parakeetModelSignature.orEmpty()

            // Phase 1: Parakeet TDT 0.6B v3 (strictly single-model: Gemma 4 & EmbeddingGemma unloaded)
            val voiceNotesNeedingAsr = initialItems.filter { item ->
                item.isVoiceNote && (
                    item.contentText.isNullOrBlank() ||
                        item.asrModelSignature != parakeetSig ||
                        (item.processingStatus == ProcessingStatus.FAILED && item.asrModelSignature != parakeetSig)
                    )
            }

            if (voiceNotesNeedingAsr.isNotEmpty()) {
                _state.value = IndexingState(
                    isRunning = true,
                    phase = IndexingPhase.TRANSCRIBING_PARAKEET,
                    completedCount = 0,
                    totalCount = voiceNotesNeedingAsr.size,
                    currentDetail = "Loading Parakeet TDT 0.6B v3 (${settings.parakeetBackend.label})…",
                )

                coroutineScope {
                    var nextPrefetchedAudio: Deferred<AudioChunker.PreparedFloatAudio?>? =
                        voiceNotesNeedingAsr.firstOrNull()?.let { first ->
                            async(Dispatchers.Default) { prepareAudioForParakeet(first) }
                        }
                    try {
                        modelManager.withParakeetAsr(
                            modelPath = parakeetPath,
                            preferredBackend = settings.parakeetBackend,
                            reason = "Transcribing ${voiceNotesNeedingAsr.size} voice note(s)",
                            unloadAfter = true,
                        ) { parakeet ->
                            voiceNotesNeedingAsr.forEachIndexed { idx, item ->
                                currentCoroutineContext().ensureActive()
                                val currentAudio = try {
                                    nextPrefetchedAudio?.await()
                                } finally {
                                    nextPrefetchedAudio = voiceNotesNeedingAsr.getOrNull(idx + 1)?.let { upcoming ->
                                        async(Dispatchers.Default) { prepareAudioForParakeet(upcoming) }
                                    }
                                }
                                _state.value = _state.value.copy(
                                    completedCount = idx,
                                    totalCount = voiceNotesNeedingAsr.size,
                                    currentDetail = "Transcribing \"${item.title}\" (${idx + 1}/${voiceNotesNeedingAsr.size})…",
                                )
                                repository.updateProcessingStatus(item.id, ProcessingStatus.PROCESSING)
                                try {
                                    val asrStartMs = System.currentTimeMillis()
                                    val prepared = currentAudio ?: run {
                                        val file = repository.audioFileFor(item)
                                            ?: error("Audio file missing for ${item.title}")
                                        require(file.exists()) { "Audio file not found: ${file.name}" }
                                        AudioChunker.decodeToMono16kFloatForAsr(file, enhanceSpeech = true)
                                    }
                                    require(prepared.hasDecodableAudio) {
                                        "Audio recording contained no decodable samples."
                                    }
                                    prepared.metrics?.let { m ->
                                        Log.i(
                                            TAG,
                                            "Parakeet DSP[${item.id}]: peak=%.4f outRms=%.3f tilt=%.1fdB gain=%.1fdB samples=%d->%d"
                                                .format(
                                                    m.inputPeak,
                                                    m.outputRms,
                                                    m.spectralTiltDb,
                                                    m.appliedGainDb,
                                                    m.trimmedFromSamples,
                                                    m.trimmedToSamples,
                                                ),
                                        )
                                    }
                                    val transcript = if (prepared.mono16kSamples.isEmpty()) {
                                        ""
                                    } else {
                                        parakeet.transcribeMono16k(prepared.mono16kSamples) { winIdx, totalWins ->
                                            if (totalWins > 1) {
                                                _state.value = _state.value.copy(
                                                    currentDetail = "Transcribing \"${item.title}\" (window ${winIdx + 1}/$totalWins)…",
                                                )
                                            }
                                        }
                                    }
                                    currentCoroutineContext().ensureActive()
                                    if (cancelRequested) throw CancellationException("Indexing cancelled")

                                    val finalTranscript = transcript.trim().ifEmpty { NO_SPEECH_PLACEHOLDER }
                                    repository.saveVoiceTranscript(
                                        id = item.id,
                                        transcript = finalTranscript,
                                        asrModelSignature = parakeetSig,
                                        status = ProcessingStatus.QUEUED,
                                    )
                                    Log.i(
                                        TAG,
                                        "Parakeet transcribed ${item.id} in ${System.currentTimeMillis() - asrStartMs} ms (${finalTranscript.length} chars)",
                                    )
                                } catch (ce: CancellationException) {
                                    repository.updateProcessingStatus(item.id, ProcessingStatus.NONE)
                                    throw ce
                                } catch (e: Throwable) {
                                    if (cancelRequested) {
                                        repository.updateProcessingStatus(item.id, ProcessingStatus.NONE)
                                        throw CancellationException("Indexing cancelled", e)
                                    }
                                    Log.e(TAG, "Parakeet transcription failed for ${item.id}", e)
                                    failedAsrIds.add(item.id)
                                    repository.updateProcessingStatus(
                                        item.id,
                                        ProcessingStatus.FAILED,
                                        error = "Transcription failed: ${e.message ?: e.javaClass.simpleName}",
                                    )
                                }
                            }
                        }
                    } finally {
                        nextPrefetchedAudio?.cancel()
                    }
                }
            }

            currentCoroutineContext().ensureActive()

            // Phase 2: Gemma 4 E4B (Parakeet is now guaranteed UNLOADED; Gemma 4 NEVER loads audio!)
            val postAsrItems = repository.items.value
            val itemsNeedingExtraction = postAsrItems.filter { item ->
                if (item.id in failedAsrIds) return@filter false
                if (item.isVoiceNote && item.contentText.isNullOrBlank()) return@filter false
                item.contentText.isNullOrBlank() ||
                    item.llmModelSignature != gemmaSig ||
                    item.processingStatus == ProcessingStatus.NONE ||
                    item.processingStatus == ProcessingStatus.QUEUED ||
                    item.processingStatus == ProcessingStatus.PROCESSING ||
                    item.processingStatus == ProcessingStatus.FAILED
            }

            val hasExistingIndexedText = postAsrItems.any { !it.contentText.isNullOrBlank() }
            val hasNeverGeneratedSuggestions = repository.suggestions.value.isEmpty() &&
                repository.hiddenSuggestions.value.isEmpty()
            val mayRefreshSuggestions = itemsNeedingExtraction.isNotEmpty() ||
                forceSuggestionsRefresh ||
                (hasExistingIndexedText && hasNeverGeneratedSuggestions)

            if (itemsNeedingExtraction.isNotEmpty() || mayRefreshSuggestions) {
                val needsVision = itemsNeedingExtraction.any { it.isVisualMedia }
                val maxTokens = if (needsVision) {
                    LiteRtModelManager.MULTIMODAL_MAX_TOKENS
                } else {
                    LiteRtModelManager.INSIGHTS_MAX_TOKENS
                }

                if (itemsNeedingExtraction.isNotEmpty()) {
                    _state.value = IndexingState(
                        isRunning = true,
                        phase = IndexingPhase.EXTRACTING_GEMMA,
                        completedCount = 0,
                        totalCount = itemsNeedingExtraction.size,
                        currentDetail = "Loading Gemma 4 E4B (${settings.gemmaBackend.label})…",
                    )
                } else {
                    _state.value = IndexingState(
                        isRunning = true,
                        phase = IndexingPhase.GENERATING_SUGGESTIONS,
                        completedCount = 0,
                        totalCount = 1,
                        currentDetail = "Loading Gemma 4 E4B (${settings.gemmaBackend.label})…",
                    )
                }

                coroutineScope {
                    // Overlap CPU image decoding of the first visual capture with Gemma 4 GPU initialization
                    var nextPrefetchedImage: Deferred<ByteArray?>? =
                        itemsNeedingExtraction.firstOrNull()?.let { first ->
                            if (first.isVisualMedia) async(Dispatchers.Default) { prepareImageForLlm(first) } else null
                        }
                    try {
                        modelManager.withGemmaLlm(
                            modelPath = gemmaPath,
                            preferredBackend = settings.gemmaBackend,
                            reason = if (itemsNeedingExtraction.isNotEmpty()) {
                                "Analyzing ${itemsNeedingExtraction.size} capture(s)"
                            } else {
                                "Generating Mind Space suggestions"
                            },
                            requireVision = needsVision,
                            maxNumTokens = maxTokens,
                            unloadAfter = true,
                        ) { gemma ->
                            itemsNeedingExtraction.forEachIndexed { idx, item ->
                                currentCoroutineContext().ensureActive()
                                val currentImageBytes = try {
                                    nextPrefetchedImage?.await()
                                } finally {
                                    val upcoming = itemsNeedingExtraction.getOrNull(idx + 1)
                                    nextPrefetchedImage = if (upcoming?.isVisualMedia == true) {
                                        async(Dispatchers.Default) { prepareImageForLlm(upcoming) }
                                    } else {
                                        null
                                    }
                                }
                                _state.value = _state.value.copy(
                                    completedCount = idx,
                                    totalCount = itemsNeedingExtraction.size,
                                    currentDetail = when (item.type) {
                                        TimelineItemType.VOICE_NOTE ->
                                            "Summarizing voice note \"${item.title}\" (${idx + 1}/${itemsNeedingExtraction.size})…"
                                        TimelineItemType.SCREENSHOT ->
                                            "Reading screenshot \"${item.title}\" (${idx + 1}/${itemsNeedingExtraction.size})…"
                                        TimelineItemType.PHOTO ->
                                            "Analyzing photo \"${item.title}\" (${idx + 1}/${itemsNeedingExtraction.size})…"
                                        TimelineItemType.TEXT_NOTE ->
                                            "Summarizing note \"${item.title}\" (${idx + 1}/${itemsNeedingExtraction.size})…"
                                    },
                                )

                                repository.updateProcessingStatus(item.id, ProcessingStatus.PROCESSING)
                                try {
                                    val itemStartMs = System.currentTimeMillis()
                                    when (item.type) {
                                        TimelineItemType.VOICE_NOTE -> processTranscribedVoiceNote(
                                            item = item,
                                            gemma = gemma,
                                            settings = settings,
                                        )

                                        TimelineItemType.SCREENSHOT,
                                        TimelineItemType.PHOTO -> processVisualItem(
                                            item = item,
                                            gemma = gemma,
                                            settings = settings,
                                            hasEmbeddingModel = true,
                                            prefetchedImageBytes = currentImageBytes,
                                        )

                                        TimelineItemType.TEXT_NOTE -> processTextNote(
                                            item = item,
                                            gemma = gemma,
                                            settings = settings,
                                            hasEmbeddingModel = true,
                                        )
                                    }
                                    Log.i(TAG, "Extracted ${item.type.name} ${item.id} in ${System.currentTimeMillis() - itemStartMs} ms")
                                    newlyExtractedIds.add(item.id)
                                } catch (ce: CancellationException) {
                                    val fallbackStatus = if (item.isVoiceNote && item.asrModelSignature == parakeetSig) {
                                        ProcessingStatus.QUEUED
                                    } else {
                                        ProcessingStatus.NONE
                                    }
                                    repository.updateProcessingStatus(item.id, fallbackStatus)
                                    throw ce
                                } catch (e: Throwable) {
                                    if (cancelRequested) {
                                        val fallbackStatus = if (item.isVoiceNote && item.asrModelSignature == parakeetSig) {
                                            ProcessingStatus.QUEUED
                                        } else {
                                            ProcessingStatus.NONE
                                        }
                                        repository.updateProcessingStatus(item.id, fallbackStatus)
                                        throw CancellationException("Indexing cancelled", e)
                                    }
                                    Log.e(TAG, "Failed extracting item ${item.id}", e)
                                    repository.updateProcessingStatus(
                                        item.id,
                                        ProcessingStatus.FAILED,
                                        error = e.message ?: e.javaClass.simpleName,
                                    )
                                }
                            }

                            currentCoroutineContext().ensureActive()

                            // Generate incremental Mind Space insights while Gemma 4 is already warm in GPU RAM.
                            val latestIndexed = repository.items.value.filter { !it.contentText.isNullOrBlank() }
                            val stillNeverGenerated = repository.suggestions.value.isEmpty() &&
                                repository.hiddenSuggestions.value.isEmpty()
                            val shouldRefreshSuggestions = latestIndexed.isNotEmpty() &&
                                (newlyExtractedIds.isNotEmpty() || forceSuggestionsRefresh || stillNeverGenerated)

                            if (shouldRefreshSuggestions) {
                                val targetPool = if (forceSuggestionsRefresh || newlyExtractedIds.isEmpty()) {
                                    val fourteenDaysAgo = System.currentTimeMillis() - 14L * 86_400_000L
                                    latestIndexed
                                        .filter { it.createdAtEpochMs >= fourteenDaysAgo }
                                        .ifEmpty { latestIndexed }
                                        .take(MAX_MANUAL_REFRESH_ITEMS)
                                } else {
                                    latestIndexed.filter { it.id in newlyExtractedIds }
                                }
                                generateSuggestionsWithRunner(
                                    gemma = gemma,
                                    targetItems = targetPool,
                                )
                            }
                        }
                    } finally {
                        nextPrefetchedImage?.cancel()
                    }
                }
            }

            currentCoroutineContext().ensureActive()

            // Phase 3: EmbeddingGemma 2 (Text + Vision) vector generation (Parakeet & Gemma 4 UNLOADED)
            val refreshedItems = repository.items.value
            val itemsNeedingEmbedding = selectItemsNeedingEmbedding(
                items = refreshedItems,
                embedModelSignature = embedSig,
                embedSupportsVision = true,
            ).filterNot { it.id in failedAsrIds }

            if (itemsNeedingEmbedding.isNotEmpty()) {
                val embedNeedsVision = itemsNeedingEmbedding.any { it.isVisualMedia }
                _state.value = IndexingState(
                    isRunning = true,
                    phase = IndexingPhase.EMBEDDING_VECTORS,
                    completedCount = 0,
                    totalCount = itemsNeedingEmbedding.size,
                    currentDetail = "Loading EmbeddingGemma 2 (${settings.embeddingBackend.label})…",
                )

                modelManager.withEmbeddingModel(
                    modelPath = embedPath,
                    preferredBackend = settings.embeddingBackend,
                    reason = "Embedding ${itemsNeedingEmbedding.size} item(s)",
                    requireVision = embedNeedsVision,
                    unloadAfter = true,
                ) { embedder ->
                    val embedStartMs = System.currentTimeMillis()
                    itemsNeedingEmbedding.forEachIndexed { idx, item ->
                        currentCoroutineContext().ensureActive()
                        _state.value = _state.value.copy(
                            completedCount = idx,
                            totalCount = itemsNeedingEmbedding.size,
                            currentDetail = "Embedding \"${item.title}\" (${idx + 1}/${itemsNeedingEmbedding.size})…",
                        )

                        try {
                            val chunkEntities = ArrayList<TimelineChunk>()
                            var nextChunkIdx = 0

                            if (!item.contentText.isNullOrBlank()) {
                                val timestampLabel = FULL_TIME_FORMAT.format(
                                    Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
                                )
                                val typeLabel = when (item.type) {
                                    TimelineItemType.VOICE_NOTE -> "Voice Note"
                                    TimelineItemType.SCREENSHOT -> "Screenshot"
                                    TimelineItemType.PHOTO -> "Photo"
                                    TimelineItemType.TEXT_NOTE -> "Text Note"
                                }
                                val composite = buildString {
                                    append("Captured: ").append(timestampLabel).append('\n')
                                    append("Type: ").append(typeLabel).append('\n')
                                    if (!item.summary.isNullOrBlank()) {
                                        append("Summary: ").append(item.summary).append('\n')
                                    }
                                    if (item.tags.isNotEmpty()) {
                                        append("Tags: ").append(item.tags.joinToString(", ")).append('\n')
                                    }
                                    append(item.contentText)
                                }
                                val textChunks = TextChunker.chunk(composite)
                                currentCoroutineContext().ensureActive()
                                val vectors = embedder.embedDocumentsBatch(item.title, textChunks)
                                textChunks.forEachIndexed { chunkIdx, chunkText ->
                                    chunkEntities.add(
                                        TimelineChunk(
                                            itemId = item.id,
                                            chunkIndex = nextChunkIdx++,
                                            chunkText = chunkText,
                                            embedding = vectors[chunkIdx],
                                            modelSignature = embedSig,
                                        ),
                                    )
                                }
                            }

                            // Embed screenshot/photo pixels directly into the shared Text + Vision space
                            if (item.isVisualMedia && embedder.supportsVision) {
                                val visionPixels = ((embedder.visionTokensPerImage ?: 140) * 9 * 256)
                                    .coerceIn(161_280, EMBED_VISION_MAX_PIXELS)
                                val imgBytes = loadVisualJpegBytes(
                                    item = item,
                                    maxPixels = visionPixels,
                                    maxEdgePx = EMBED_VISION_MAX_EDGE_PX,
                                    jpegQuality = EMBED_VISION_JPEG_QUALITY,
                                )
                                if (imgBytes != null && imgBytes.isNotEmpty()) {
                                    currentCoroutineContext().ensureActive()
                                    val visualVec = runCatching {
                                        embedder.embedImage(imgBytes)
                                    }.onFailure { err ->
                                        Log.w(TAG, "Visual embedding skipped for ${item.id}: ${err.message}", err)
                                    }.getOrNull()
                                    if (visualVec != null && visualVec.isNotEmpty()) {
                                        chunkEntities.add(
                                            TimelineChunk(
                                                itemId = item.id,
                                                chunkIndex = nextChunkIdx++,
                                                chunkText = item.summary?.takeIf { it.isNotBlank() }
                                                    ?: "[Visual embedding: ${item.title}]",
                                                embedding = visualVec,
                                                modelSignature = embedSig,
                                            ),
                                        )
                                    }
                                }
                            }

                            if (chunkEntities.isNotEmpty()) {
                                repository.saveChunksAndMarkIndexed(
                                    itemId = item.id,
                                    chunks = chunkEntities,
                                    embedModelSignature = embedSig,
                                )
                            } else {
                                repository.updateProcessingStatus(
                                    item.id,
                                    ProcessingStatus.FAILED,
                                    error = "No embeddable text or image content available.",
                                )
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Throwable) {
                            if (cancelRequested) {
                                throw CancellationException("Indexing cancelled", e)
                            }
                            Log.e(TAG, "Failed embedding item ${item.id}", e)
                            repository.updateProcessingStatus(
                                item.id,
                                ProcessingStatus.FAILED,
                                error = "Embedding failed: ${e.message ?: e.javaClass.simpleName}",
                            )
                        }
                    }
                    Log.i(TAG, "Embedded ${itemsNeedingEmbedding.size} item(s) in ${System.currentTimeMillis() - embedStartMs} ms")
                }
            }

            currentCoroutineContext().ensureActive()

            if (cancelRequested) {
                throw CancellationException("Indexing cancelled")
            }

            val completionDetail = if (failedAsrIds.isNotEmpty()) {
                "Indexing finished (${failedAsrIds.size} voice note(s) failed transcription). Models unloaded."
            } else {
                "Indexing complete. Models unloaded."
            }

            _state.value = IndexingState(
                isRunning = false,
                isCancelling = false,
                phase = IndexingPhase.DONE,
                completedCount = 1,
                totalCount = 1,
                currentDetail = completionDetail,
                lastCompletedAtMs = System.currentTimeMillis(),
            )
        } catch (ce: CancellationException) {
            if (!cancelRequested) {
                _state.value = IndexingState(
                    isRunning = false,
                    isCancelling = false,
                    phase = IndexingPhase.CANCELLED,
                    currentDetail = "Indexing paused. Models unloaded.",
                )
            }
        } catch (t: Throwable) {
            if (cancelRequested) {
                // Cancellation already handled by stopIndexing()
            } else {
                Log.e(TAG, "Indexing pipeline failed", t)
                _state.value = IndexingState(
                    isRunning = false,
                    isCancelling = false,
                    phase = IndexingPhase.ERROR,
                    currentDetail = "Indexing failed",
                    lastError = t.message ?: t.javaClass.simpleName,
                )
            }
        } finally {
            val myJob = currentCoroutineContext()[Job]
            synchronized(jobLock) {
                if (activeJob === myJob) {
                    activeJob = null
                }
            }
            // Strictly release native memory when indexing finishes or aborts, even if cancelled
            withContext(NonCancellable) {
                modelManager.unloadAll()
            }
        }
    }

    private fun prepareAudioForParakeet(item: TimelineItem): AudioChunker.PreparedFloatAudio? = runCatching {
        val file = repository.audioFileFor(item)?.takeIf { it.exists() } ?: return null
        AudioChunker.decodeToMono16kFloatForAsr(file, enhanceSpeech = true)
    }.getOrNull()

    private fun prepareImageForLlm(item: TimelineItem): ByteArray? = runCatching {
        loadVisualJpegBytes(
            item = item,
            maxPixels = LLM_VISION_MAX_PIXELS,
            maxEdgePx = LLM_VISION_MAX_EDGE_PX,
            jpegQuality = LLM_VISION_JPEG_QUALITY,
        )
    }.getOrNull()

    private inline fun <reified T> decodeLlmJson(
        raw: String,
        onSalvaged: () -> Unit = {},
    ): T? {
        val strictText = LlmJsonExtractor.extractObject(raw) ?: raw
        runCatching { json.decodeFromString<T>(strictText) }.getOrNull()?.let { return it }
        val salvaged = LlmJsonExtractor.salvageTruncatedObject(raw) ?: return null
        return runCatching { json.decodeFromString<T>(salvaged) }.getOrNull()?.also { onSalvaged() }
    }

    private suspend fun extractTextMetadataWithRetry(
        item: TimelineItem,
        fullText: String,
        kindLabel: String,
        bodyHeading: String,
        timestampLabel: String,
        gemma: GemmaSessionRunner,
    ): VoiceExtractionDto? {
        for (attemptIdx in METADATA_RETRY_CHAR_BUDGETS.indices) {
            currentCoroutineContext().ensureActive()
            val charBudget = METADATA_RETRY_CHAR_BUDGETS[attemptIdx]
            val promptBody = truncateForPrompt(fullText, charBudget)
            val metaPrompt = """
                Analyze this personal $kindLabel on $timestampLabel.
                $bodyHeading:
                $promptBody

                Respond ONLY with minified single-line JSON (no markdown, no extra whitespace):
                {"title":"3-6 word title","summary":"1 concise sentence","tags":["up to 4 lowercase tags"],"actionItems":[],"datesOrTimes":[],"locations":[],"ideas":[]}
            """.trimIndent()

            val raw = try {
                gemma.generateText(
                    prompt = metaPrompt,
                    systemInstruction = "Extract concise personal memory metadata as minified single-line valid JSON only.",
                    maxOutputTokens = LiteRtModelManager.METADATA_MAX_OUTPUT_TOKENS,
                    temperature = 0.1,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (cancelRequested) throw CancellationException("Indexing cancelled", err)
                val nextBudget = METADATA_RETRY_CHAR_BUDGETS.getOrNull(attemptIdx + 1)
                if (GemmaSessionRunner.isContextLimitError(err) && nextBudget != null && fullText.length > nextBudget) {
                    Log.w(
                        TAG,
                        "Context limit hit summarizing ${item.type.name} ${item.id} at $charBudget chars; retrying with $nextBudget chars",
                    )
                    continue
                }
                Log.w(TAG, "${item.type.name} metadata generation failed for ${item.id}: ${err.message}")
                return null
            }

            val parsed = decodeLlmJson<VoiceExtractionDto>(raw) {
                Log.i(TAG, "Salvaged truncated metadata JSON for ${item.type.name} ${item.id}")
            }
            if (parsed != null) return parsed
            Log.w(TAG, "${item.type.name} metadata JSON parse failed for ${item.id} (rawLen=${raw.length})")
            return null
        }
        return null
    }

    private suspend fun analyzeVisualWithContextRetry(
        item: TimelineItem,
        primaryImageBytes: ByteArray,
        prompt: String,
        systemInstruction: String?,
        maxOutputTokens: Int,
        temperature: Double = 0.15,
        gemma: GemmaSessionRunner,
    ): String {
        return try {
            gemma.analyzeImage(
                imageBytes = primaryImageBytes,
                prompt = prompt,
                systemInstruction = systemInstruction,
                maxOutputTokens = maxOutputTokens,
                temperature = temperature,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            if (cancelRequested) throw CancellationException("Indexing cancelled", err)
            if (!GemmaSessionRunner.isContextLimitError(err)) throw err

            Log.w(
                TAG,
                "Context limit hit analyzing ${item.type.name} ${item.id}; retrying with smaller image budget",
            )
            currentCoroutineContext().ensureActive()
            val smallerBytes = loadVisualJpegBytes(
                item = item,
                maxPixels = LLM_VISION_FALLBACK_MAX_PIXELS,
                maxEdgePx = LLM_VISION_FALLBACK_MAX_EDGE_PX,
                jpegQuality = LLM_VISION_FALLBACK_JPEG_QUALITY,
            ) ?: primaryImageBytes
            gemma.analyzeImage(
                imageBytes = smallerBytes,
                prompt = prompt,
                systemInstruction = systemInstruction,
                maxOutputTokens = minOf(maxOutputTokens, LiteRtModelManager.METADATA_MAX_OUTPUT_TOKENS),
                temperature = temperature,
            )
        }
    }

    private suspend fun processTranscribedVoiceNote(
        item: TimelineItem,
        gemma: GemmaSessionRunner,
        settings: AppSettings,
    ) {
        val fullTranscript = item.contentText?.trim().orEmpty()
        if (fullTranscript.isEmpty() || fullTranscript == NO_SPEECH_PLACEHOLDER) {
            repository.saveLlmExtraction(
                id = item.id,
                newTitle = null,
                contentText = NO_SPEECH_PLACEHOLDER,
                summary = null,
                tags = emptyList(),
                signals = ExtractedSignals(),
                llmModelSignature = settings.gemmaModelSignature.orEmpty(),
                status = ProcessingStatus.QUEUED,
            )
            return
        }

        val timestampLabel = FULL_TIME_FORMAT.format(
            Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
        )

        val extracted = extractTextMetadataWithRetry(
            item = item,
            fullText = fullTranscript,
            kindLabel = "voice note recorded",
            bodyHeading = "Transcript",
            timestampLabel = timestampLabel,
            gemma = gemma,
        )

        currentCoroutineContext().ensureActive()
        if (cancelRequested) throw CancellationException("Indexing cancelled")

        repository.saveLlmExtraction(
            id = item.id,
            newTitle = extracted?.title?.take(64),
            contentText = fullTranscript,
            summary = extracted?.summary?.takeIf { it.isNotBlank() },
            tags = extracted?.tags?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()?.take(5)
                ?: emptyList(),
            signals = ExtractedSignals(
                actionItems = extracted?.actionItems?.filter { it.isNotBlank() } ?: emptyList(),
                datesOrTimes = extracted?.datesOrTimes?.filter { it.isNotBlank() } ?: emptyList(),
                locations = extracted?.locations?.filter { it.isNotBlank() } ?: emptyList(),
                ideas = extracted?.ideas?.filter { it.isNotBlank() } ?: emptyList(),
            ),
            llmModelSignature = settings.gemmaModelSignature.orEmpty(),
            status = ProcessingStatus.QUEUED,
        )
    }

    private suspend fun processVisualItem(
        item: TimelineItem,
        gemma: GemmaSessionRunner,
        settings: AppSettings,
        hasEmbeddingModel: Boolean,
        prefetchedImageBytes: ByteArray? = null,
    ) {
        val imageBytes = prefetchedImageBytes ?: loadVisualJpegBytes(
            item = item,
            maxPixels = LLM_VISION_MAX_PIXELS,
            maxEdgePx = LLM_VISION_MAX_EDGE_PX,
            jpegQuality = LLM_VISION_JPEG_QUALITY,
        ) ?: error("Original image missing or unreadable for ${item.title}")

        val timestampLabel = FULL_TIME_FORMAT.format(
            Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
        )
        val subject = if (item.isPhoto) "photo" else "phone screenshot"

        val visionPrompt = """
            Analyze this $subject captured on $timestampLabel.
            Read the key visible text and identify what the $subject is about.
            Respond ONLY with minified single-line JSON (no markdown, no extra whitespace):
            {"title":"3-6 word title","extractedText":"key readable text (concise, up to ~120 words)","description":"brief visual context (scene, object, app, receipt, map, message, webpage)","summary":"1 concise sentence","tags":["up to 4 lowercase tags"],"actionItems":[],"datesOrTimes":[],"locations":[],"ideas":[]}
        """.trimIndent()

        val raw = analyzeVisualWithContextRetry(
            item = item,
            primaryImageBytes = imageBytes,
            prompt = visionPrompt,
            systemInstruction = "Extract concise OCR text and memory metadata from images as minified single-line valid JSON only.",
            maxOutputTokens = LiteRtModelManager.VISION_MAX_OUTPUT_TOKENS,
            gemma = gemma,
        )

        var extracted = runCatching {
            val jsonText = LlmJsonExtractor.extractObject(raw) ?: raw
            json.decodeFromString<ScreenshotExtractionDto>(jsonText)
        }.getOrNull()?.takeIf { it.hasUsableContent() }

        if (extracted == null) {
            val salvaged = LlmJsonExtractor.salvageTruncatedObject(raw)?.let { repaired ->
                runCatching { json.decodeFromString<ScreenshotExtractionDto>(repaired) }.getOrNull()
            }?.takeIf { it.hasSubstantialContent() }
            if (salvaged != null) {
                Log.i(TAG, "Salvaged truncated visual OCR JSON for ${item.id} (rawLen=${raw.length})")
                extracted = salvaged
            }
        }

        var fallbackPlainText: String? = null
        if (extracted == null) {
            Log.w(TAG, "Visual JSON extraction unusable for ${item.id} (rawLen=${raw.length}); retrying with plain-text description")
            currentCoroutineContext().ensureActive()
            val plainPrompt = "Describe what is shown in this $subject and list any clearly readable text in 2-4 concise sentences."
            val plainRaw = analyzeVisualWithContextRetry(
                item = item,
                primaryImageBytes = imageBytes,
                prompt = plainPrompt,
                systemInstruction = null,
                maxOutputTokens = LiteRtModelManager.VISION_MAX_OUTPUT_TOKENS,
                temperature = 0.2,
                gemma = gemma,
            )
            if (plainRaw.isNotBlank()) {
                fallbackPlainText = plainRaw
                for (attemptIdx in FALLBACK_DESC_RETRY_CHAR_BUDGETS.indices) {
                    currentCoroutineContext().ensureActive()
                    val descBudget = FALLBACK_DESC_RETRY_CHAR_BUDGETS[attemptIdx]
                    val promptDesc = truncateForPrompt(plainRaw, descBudget)
                    val metaPrompt = """
                        Convert this $subject description (captured on $timestampLabel) into minified single-line JSON only (no markdown):
                        $promptDesc

                        {"title":"3-6 word title","extractedText":"key readable text if any","description":"brief visual context","summary":"1 concise sentence","tags":["up to 4 lowercase tags"],"actionItems":[],"datesOrTimes":[],"locations":[],"ideas":[]}
                    """.trimIndent()
                    val metaRaw = try {
                        gemma.generateText(
                            prompt = metaPrompt,
                            systemInstruction = "Extract concise personal memory metadata as minified single-line valid JSON only.",
                            maxOutputTokens = LiteRtModelManager.METADATA_MAX_OUTPUT_TOKENS,
                            temperature = 0.1,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Throwable) {
                        if (cancelRequested) throw CancellationException("Indexing cancelled", err)
                        val nextBudget = FALLBACK_DESC_RETRY_CHAR_BUDGETS.getOrNull(attemptIdx + 1)
                        if (GemmaSessionRunner.isContextLimitError(err) && nextBudget != null && plainRaw.length > nextBudget) {
                            Log.w(
                                TAG,
                                "Context limit hit structuring visual fallback for ${item.id} at $descBudget chars; retrying with $nextBudget chars",
                            )
                            continue
                        }
                        break
                    }
                    extracted = decodeLlmJson<ScreenshotExtractionDto>(metaRaw) {
                        Log.i(TAG, "Salvaged truncated fallback metadata JSON for ${item.id}")
                    }?.takeIf { it.hasUsableContent() }
                    break
                }
            }
        }

        currentCoroutineContext().ensureActive()
        if (cancelRequested) throw CancellationException("Indexing cancelled")

        val combinedText = if (extracted != null) {
            buildString {
                if (!extracted.extractedText.isNullOrBlank()) {
                    append(extracted.extractedText.trim())
                }
                if (!extracted.description.isNullOrBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append("Context: ").append(extracted.description.trim())
                }
            }.ifBlank { fallbackPlainText ?: extracted.summary.orEmpty() }
        } else {
            fallbackPlainText ?: raw.takeIf { it.isNotBlank() && it != "{}" }.orEmpty()
        }

        require(combinedText.isNotBlank()) {
            "Gemma 4 returned empty visual analysis output for ${item.title}"
        }

        repository.saveLlmExtraction(
            id = item.id,
            newTitle = extracted?.title?.take(64),
            contentText = combinedText,
            summary = extracted?.summary?.takeIf { it.isNotBlank() },
            tags = extracted?.tags?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()?.take(5)
                ?: emptyList(),
            signals = ExtractedSignals(
                actionItems = extracted?.actionItems?.filter { it.isNotBlank() } ?: emptyList(),
                datesOrTimes = extracted?.datesOrTimes?.filter { it.isNotBlank() } ?: emptyList(),
                locations = extracted?.locations?.filter { it.isNotBlank() } ?: emptyList(),
                ideas = extracted?.ideas?.filter { it.isNotBlank() } ?: emptyList(),
            ),
            llmModelSignature = settings.gemmaModelSignature.orEmpty(),
            status = if (hasEmbeddingModel) ProcessingStatus.QUEUED else ProcessingStatus.COMPLETED,
        )
    }

    private suspend fun processTextNote(
        item: TimelineItem,
        gemma: GemmaSessionRunner,
        settings: AppSettings,
        hasEmbeddingModel: Boolean,
    ) {
        val noteText = item.contentText?.trim().orEmpty()
        require(noteText.isNotEmpty()) { "Text note is empty" }

        val timestampLabel = FULL_TIME_FORMAT.format(
            Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
        )

        val extracted = extractTextMetadataWithRetry(
            item = item,
            fullText = noteText,
            kindLabel = "text note written",
            bodyHeading = "Note",
            timestampLabel = timestampLabel,
            gemma = gemma,
        )

        currentCoroutineContext().ensureActive()
        if (cancelRequested) throw CancellationException("Indexing cancelled")

        repository.saveLlmExtraction(
            id = item.id,
            newTitle = extracted?.title?.take(64),
            contentText = noteText,
            summary = extracted?.summary?.takeIf { it.isNotBlank() },
            tags = extracted?.tags?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()?.take(5)
                ?: emptyList(),
            signals = ExtractedSignals(
                actionItems = extracted?.actionItems?.filter { it.isNotBlank() } ?: emptyList(),
                datesOrTimes = extracted?.datesOrTimes?.filter { it.isNotBlank() } ?: emptyList(),
                locations = extracted?.locations?.filter { it.isNotBlank() } ?: emptyList(),
                ideas = extracted?.ideas?.filter { it.isNotBlank() } ?: emptyList(),
            ),
            llmModelSignature = settings.gemmaModelSignature.orEmpty(),
            status = if (hasEmbeddingModel) ProcessingStatus.QUEUED else ProcessingStatus.COMPLETED,
        )
    }

    private fun buildSuggestionsPrompt(
        batch: List<TimelineItem>,
        knownExisting: List<TimelineSuggestion>,
        nowLabel: String,
        maxContextChars: Int,
        maxAvoidChars: Int,
    ): String {
        val avoidBlock = if (knownExisting.isNotEmpty() && maxAvoidChars > 0) {
            val sb = StringBuilder()
            for (s in knownExisting.take(15)) {
                val line = "- [${s.category.name}] ${s.title.take(50)}: ${s.detail.take(60)}"
                if (sb.length + line.length + 1 > maxAvoidChars) break
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
            }
            if (sb.isNotEmpty()) {
                "\n\nAlready tracked or hidden by the user (DO NOT repeat or rephrase these):\n$sb"
            } else {
                ""
            }
        } else {
            ""
        }

        val snippetCap = if (maxContextChars < MAX_SUGGESTIONS_CONTEXT_CHARS) 120 else 220
        val entriesBuilder = StringBuilder()
        batch.forEachIndexed { idx, item ->
            val num = idx + 1
            val stamp = FULL_TIME_FORMAT.format(
                Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
            )
            val snippet = item.contentText.orEmpty().take(snippetCap)
            val signalsLine = buildList {
                if (item.signals.actionItems.isNotEmpty()) add("tasks=${item.signals.actionItems.joinToString("; ")}")
                if (item.signals.datesOrTimes.isNotEmpty()) add("times=${item.signals.datesOrTimes.joinToString("; ")}")
                if (item.signals.locations.isNotEmpty()) add("places=${item.signals.locations.joinToString("; ")}")
                if (item.signals.ideas.isNotEmpty()) add("ideas=${item.signals.ideas.joinToString("; ")}")
            }.joinToString(" | ").take(snippetCap)
            val kindTag = when (item.type) {
                TimelineItemType.VOICE_NOTE -> "Voice"
                TimelineItemType.SCREENSHOT -> "Shot"
                TimelineItemType.PHOTO -> "Photo"
                TimelineItemType.TEXT_NOTE -> "Note"
            }
            val entry = buildString {
                append("[$num] $kindTag ($stamp): ${item.title.take(80)}")
                if (!item.summary.isNullOrBlank()) append("\nSummary: ${item.summary.take(160)}")
                if (snippet.isNotBlank()) append("\nText: $snippet")
                if (signalsLine.isNotEmpty()) append("\nSignals: $signalsLine")
            }
            if (entriesBuilder.isNotEmpty() &&
                entriesBuilder.length + entry.length + 2 > maxContextChars
            ) {
                return@forEachIndexed
            }
            if (entriesBuilder.isNotEmpty()) entriesBuilder.append("\n\n")
            entriesBuilder.append(entry)
        }
        val entriesContext = entriesBuilder.toString()

        return """
            Now: $nowLabel.
            Captures:
            $entriesContext$avoidBlock

            Extract every genuinely useful NEW memory highlight from the captures above (ACTION_ITEM, UPCOMING, IDEA, LOCATION, or NOTE). Skip trivial captures with nothing actionable or notable; never suggest external apps; never repeat anything in the already tracked/hidden list (return {"suggestions":[]} if nothing new). Resolve relative dates like "tomorrow" against each capture's timestamp and compare against Now ($nowLabel): NEVER classify an already-past date/time as UPCOMING (skip past events unless follow-up is still needed as ACTION_ITEM or NOTE). Format timeHint concisely (e.g. "Thu, Dec 31 · 15:00"), not raw ISO timestamps.
            Compact JSON only:
            {"suggestions":[{"category":"ACTION_ITEM|UPCOMING|IDEA|LOCATION|NOTE","title":"3-6 words","detail":"1 short sentence","timeHint":null,"locationHint":null,"sources":[1]}]}
        """.trimIndent()
    }

    private suspend fun generateSuggestionsWithRunner(
        gemma: GemmaSessionRunner,
        targetItems: List<TimelineItem>,
    ) {
        if (targetItems.isEmpty()) return
        val startMs = System.currentTimeMillis()
        val nowMs = startMs
        val nowLabel = FULL_TIME_FORMAT.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()))

        val batches = targetItems.chunked(SUGGESTION_BATCH_SIZE)
        val knownExisting = ArrayList<TimelineSuggestion>(
            repository.suggestions.value.size + repository.hiddenSuggestions.value.size + targetItems.size,
        ).apply {
            addAll(repository.suggestions.value)
            addAll(repository.hiddenSuggestions.value)
        }
        val mergedNewInsights = ArrayList<TimelineSuggestion>()

        batches.forEachIndexed { batchIdx, batch ->
            currentCoroutineContext().ensureActive()
            _state.value = IndexingState(
                isRunning = true,
                phase = IndexingPhase.GENERATING_SUGGESTIONS,
                completedCount = batchIdx,
                totalCount = batches.size,
                currentDetail = if (batches.size > 1) {
                    "Finding Mind Space insights (batch ${batchIdx + 1}/${batches.size})…"
                } else {
                    "Finding Mind Space insights with Gemma 4…"
                },
            )

            var parsed: SuggestionsWrapperDto? = null
            for (attemptIdx in SUGGESTION_RETRY_BUDGETS.indices) {
                currentCoroutineContext().ensureActive()
                val (contextBudget, avoidBudget) = SUGGESTION_RETRY_BUDGETS[attemptIdx]
                val prompt = buildSuggestionsPrompt(
                    batch = batch,
                    knownExisting = knownExisting,
                    nowLabel = nowLabel,
                    maxContextChars = contextBudget,
                    maxAvoidChars = avoidBudget,
                )
                val raw = try {
                    gemma.generateText(
                        prompt = prompt,
                        systemInstruction = "Output compact valid JSON only. Use integer capture numbers in sources.",
                        maxOutputTokens = LiteRtModelManager.SUGGESTIONS_MAX_OUTPUT_TOKENS,
                        temperature = 0.2,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    if (cancelRequested) throw CancellationException("Indexing cancelled", err)
                    val nextBudget = SUGGESTION_RETRY_BUDGETS.getOrNull(attemptIdx + 1)
                    if (GemmaSessionRunner.isContextLimitError(err) && nextBudget != null) {
                        Log.w(
                            TAG,
                            "Context limit hit on insights batch ${batchIdx + 1}/${batches.size} ($contextBudget/$avoidBudget chars); retrying with ${nextBudget.first}/${nextBudget.second} chars",
                        )
                        continue
                    }
                    Log.w(TAG, "Suggestion generation failed on batch ${batchIdx + 1}/${batches.size}", err)
                    break
                }
                Log.i(
                    TAG,
                    "Generated insights batch ${batchIdx + 1}/${batches.size} in ${System.currentTimeMillis() - startMs} ms (${raw.length} chars)",
                )
                parsed = decodeLlmJson<SuggestionsWrapperDto>(raw) {
                    Log.i(TAG, "Salvaged truncated insights JSON on batch ${batchIdx + 1}/${batches.size}")
                }
                break
            }

            val batchCandidates = parsed?.suggestions
                ?.filter { it.title.isNotBlank() && it.detail.isNotBlank() }
                ?.mapIndexedNotNull { offset, dto ->
                    val cat = runCatching { SuggestionCategory.valueOf(dto.category.trim().uppercase()) }
                        .getOrDefault(SuggestionCategory.NOTE)
                    val resolvedSourceIds = dto.sources
                        .mapNotNull { num -> batch.getOrNull(num - 1)?.id }
                        .distinct()
                    val refMs = resolvedSourceIds.firstOrNull()
                        ?.let { id -> batch.find { it.id == id }?.createdAtEpochMs }
                        ?: nowMs
                    val rawTimeHint = dto.timeHint?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
                    // Deterministically drop UPCOMING insights whose resolved date/time has already passed
                    if (cat == SuggestionCategory.UPCOMING &&
                        DateTimeHintParser.isPast(rawTimeHint, referenceEpochMs = refMs, nowMs = nowMs)
                    ) {
                        return@mapIndexedNotNull null
                    }
                    val formattedTimeHint = DateTimeHintParser.formatDisplayHint(
                        hint = rawTimeHint,
                        referenceEpochMs = refMs,
                        nowMs = nowMs,
                    )
                    TimelineSuggestion(
                        id = UUID.randomUUID().toString(),
                        category = cat,
                        title = dto.title.trim(),
                        detail = dto.detail.trim(),
                        timeHint = formattedTimeHint,
                        locationHint = dto.locationHint?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) },
                        sourceItemIds = resolvedSourceIds,
                        createdAtEpochMs = nowMs + batchIdx * 100L + offset,
                    )
                }
                .orEmpty()

            val freshForBatch = SuggestionDeduplicator.filterFreshSuggestions(
                candidates = batchCandidates,
                existing = knownExisting,
            )
            if (freshForBatch.isNotEmpty()) {
                mergedNewInsights.addAll(freshForBatch)
                knownExisting.addAll(0, freshForBatch)
            }
        }

        if (mergedNewInsights.isNotEmpty()) {
            repository.addSuggestions(mergedNewInsights)
        }
    }

    private fun loadVisualJpegBytes(
        item: TimelineItem,
        maxPixels: Int,
        maxEdgePx: Int,
        jpegQuality: Int,
    ): ByteArray? {
        val localFile = repository.localImageFileFor(item)
        val source = when {
            localFile != null -> runCatching { ImageDecoder.createSource(localFile) }.getOrNull()
            !item.mediaUri.isNullOrBlank() ->
                // Read directly from the original system MediaStore image; never silently fall back
                // to a stale cached thumbnail if the user deleted the screenshot from Gallery.
                runCatching { ImageDecoder.createSource(context.contentResolver, Uri.parse(item.mediaUri)) }.getOrNull()
            else -> repository.thumbFileFor(item)?.let { file ->
                runCatching { ImageDecoder.createSource(file) }.getOrNull()
            }
        } ?: return null

        return runCatching {
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (targetW, targetH) = computePixelBudgetSize(
                    width = info.size.width,
                    height = info.size.height,
                    maxPixels = maxPixels,
                    maxEdgePx = maxEdgePx,
                )
                if (targetW != info.size.width || targetH != info.size.height) {
                    decoder.setTargetSize(targetW, targetH)
                }
            }
            try {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }.onFailure {
            Log.w(TAG, "Failed decoding screenshot for vision analysis", it)
        }.getOrNull()
    }

    companion object {
        private const val TAG = "TimelineIndexer"
        private const val NO_SPEECH_PLACEHOLDER = "(No speech detected)"
        internal const val SUGGESTION_BATCH_SIZE = 6
        internal const val MAX_MANUAL_REFRESH_ITEMS = 24
        internal const val MAX_METADATA_INPUT_CHARS = 5_200
        private val METADATA_RETRY_CHAR_BUDGETS = intArrayOf(MAX_METADATA_INPUT_CHARS, 2_600, 1_200)
        private const val MAX_FALLBACK_DESC_CHARS = 3_000
        private val FALLBACK_DESC_RETRY_CHAR_BUDGETS = intArrayOf(MAX_FALLBACK_DESC_CHARS, 1_500)
        private const val MAX_AVOID_BLOCK_CHARS = 1_400
        private const val MAX_SUGGESTIONS_CONTEXT_CHARS = 4_000
        private val SUGGESTION_RETRY_BUDGETS = listOf(
            MAX_SUGGESTIONS_CONTEXT_CHARS to MAX_AVOID_BLOCK_CHARS,
            2_000 to 700,
        )

        /**
         * Bounds long transcripts or notes so prompts always fit comfortably inside
         * [LiteRtModelManager.UNIFIED_MAX_TOKENS] (3,072) alongside output token headroom,
         * preserving both the opening context and concluding action items/dates.
         */
        internal fun truncateForPrompt(text: String, maxChars: Int): String {
            if (text.length <= maxChars || maxChars < 64) return text
            val marker = "\n[...]\n"
            val available = maxChars - marker.length
            val headLen = (available * 7) / 10
            val tailLen = available - headLen
            return text.take(headLen).trimEnd() + marker + text.takeLast(tailLen).trimStart()
        }

        // Gemma 4 E4B screenshot OCR budget: ~1.3M pixels keeps small UI text crisp on 1272x2772 screenshots (~771x1680)
        internal const val LLM_VISION_MAX_PIXELS = 1_300_000
        internal const val LLM_VISION_MAX_EDGE_PX = 1680
        private const val LLM_VISION_JPEG_QUALITY = 92

        // Compact retry budget if a visual prompt hits Gemma 4's context or vision-token ceiling
        internal const val LLM_VISION_FALLBACK_MAX_PIXELS = 645_120
        internal const val LLM_VISION_FALLBACK_MAX_EDGE_PX = 1280
        private const val LLM_VISION_FALLBACK_JPEG_QUALITY = 85

        // EmbeddingGemma 2 native 280-soft-token pixel ceiling: 280 * 9 * 256 = 645,120 px (~544x1186 on Find X9 Pro)
        internal const val EMBED_VISION_MAX_PIXELS = 645_120
        internal const val EMBED_VISION_MAX_EDGE_PX = 1344
        private const val EMBED_VISION_JPEG_QUALITY = 90

        private val FULL_TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("EEE, MMM d, yyyy 'at' HH:mm")

        /**
         * Selects timeline items eligible for Phase 2 embedding under [embedModelSignature].
         * Screenshots/photos without extracted text are only included when the configured
         * EmbeddingGemma 2 bundle supports direct vision embeddings (`embedSupportsVision == true`).
         */
        internal fun selectItemsNeedingEmbedding(
            items: List<TimelineItem>,
            embedModelSignature: String,
            embedSupportsVision: Boolean,
        ): List<TimelineItem> = items.filter { item ->
            val hasEmbeddableContent = !item.contentText.isNullOrBlank() ||
                (item.isVisualMedia && embedSupportsVision)
            hasEmbeddableContent &&
                (item.embedModelSignature != embedModelSignature || item.processingStatus != ProcessingStatus.COMPLETED)
        }

        /**
         * Preserves original aspect ratio while respecting both a total pixel-area ceiling
         * and a longest-edge cap (never upscales smaller images).
         */
        internal fun computePixelBudgetSize(
            width: Int,
            height: Int,
            maxPixels: Int,
            maxEdgePx: Int,
        ): Pair<Int, Int> {
            if (width <= 0 || height <= 0) return 1 to 1
            val totalPixels = width.toLong() * height.toLong()
            val pixelScale = if (totalPixels > maxPixels.toLong()) {
                sqrt(maxPixels.toDouble() / totalPixels.toDouble())
            } else {
                1.0
            }
            val longest = maxOf(width, height)
            val edgeScale = if (longest > maxEdgePx) {
                maxEdgePx.toDouble() / longest.toDouble()
            } else {
                1.0
            }
            val scale = minOf(1.0, pixelScale, edgeScale)
            if (scale >= 1.0) return width to height
            return (width * scale).roundToInt().coerceAtLeast(1) to
                (height * scale).roundToInt().coerceAtLeast(1)
        }
    }
}
