package uk.usyless.usysnap.data

import kotlinx.serialization.Serializable

@Serializable
enum class AcceleratorBackend(
    val label: String,
    val detail: String,
) {
    GPU("GPU", "Recommended default (OpenCL / Mali / Adreno)"),
    CPU("CPU", "Universal fallback via YNNPACK / XNNPACK"),
    NPU("NPU", "MediaTek Dimensity 9500 NPU (recommended for MT6993 NPU models)"),
}

@Serializable
enum class TimelineItemType {
    VOICE_NOTE,
    SCREENSHOT,
    PHOTO,
    TEXT_NOTE,
}

@Serializable
data class AudioMetadata(
    val audioSource: AudioSourceOption = AudioSourceOption.UNPROCESSED,
    val sampleRateHz: Int = 48_000,
    val channelCount: Int = 1,
    val encoding: AudioEncodingOption = AudioEncodingOption.PCM_FLOAT_32,
    val waveformPeaks: List<Float> = emptyList(),
)

@Serializable
data class ExtractedSignals(
    val actionItems: List<String> = emptyList(),
    val datesOrTimes: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val ideas: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = actionItems.isEmpty() && datesOrTimes.isEmpty() && locations.isEmpty() && ideas.isEmpty()
}

data class TimelineItem(
    val id: String,
    val type: TimelineItemType,
    val title: String,
    val isDefaultTitle: Boolean = true,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long = createdAtEpochMs,
    // Voice note properties
    val audioFileName: String? = null,
    val durationMs: Long = 0L,
    val fileSizeBytes: Long = 0L,
    val audioMeta: AudioMetadata? = null,
    // Screenshot & imported photo properties
    val mediaUri: String? = null,
    val localImageFileName: String? = null,
    val thumbFileName: String? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    // AI / Indexing properties
    val contentText: String? = null,
    val summary: String? = null,
    val tags: List<String> = emptyList(),
    val signals: ExtractedSignals = ExtractedSignals(),
    val processingStatus: ProcessingStatus = ProcessingStatus.NONE,
    val processingError: String? = null,
    val llmModelSignature: String? = null,
    val embedModelSignature: String? = null,
    val asrModelSignature: String? = null,
) {
    val isVoiceNote: Boolean get() = type == TimelineItemType.VOICE_NOTE
    val isScreenshot: Boolean get() = type == TimelineItemType.SCREENSHOT
    val isPhoto: Boolean get() = type == TimelineItemType.PHOTO
    val isTextNote: Boolean get() = type == TimelineItemType.TEXT_NOTE
    val isVisualMedia: Boolean get() = type == TimelineItemType.SCREENSHOT || type == TimelineItemType.PHOTO
    val hasExternalMediaUri: Boolean
        get() = isScreenshot && !mediaUri.isNullOrBlank() && localImageFileName.isNullOrBlank()

    val isIndexed: Boolean
        get() = processingStatus == ProcessingStatus.COMPLETED && !contentText.isNullOrBlank()
}

/**
 * Shared predicate determining whether [item] still needs indexing under [settings].
 * Used consistently across the Timeline nav badge, ManualIndexingBar, Unindexed filter,
 * and periodic indexing reminder notifications.
 */
fun isItemUnindexed(
    item: TimelineItem,
    settings: AppSettings,
    hasGemmaModel: Boolean = !settings.gemmaModelPath.isNullOrBlank() && java.io.File(settings.gemmaModelPath).exists(),
    hasEmbedModel: Boolean = !settings.embeddingModelPath.isNullOrBlank() && java.io.File(settings.embeddingModelPath).exists(),
    hasParakeetModel: Boolean = !settings.parakeetModelPath.isNullOrBlank() && java.io.File(settings.parakeetModelPath).exists(),
): Boolean {
    if (item.processingStatus != ProcessingStatus.COMPLETED) return true
    if (item.contentText.isNullOrBlank()) return true
    if (item.isVoiceNote && hasParakeetModel && item.asrModelSignature != settings.parakeetModelSignature) return true
    if (hasGemmaModel && item.llmModelSignature != settings.gemmaModelSignature) return true
    if (hasEmbedModel && item.embedModelSignature != settings.embeddingModelSignature) return true
    return false
}

data class RequiredModelsStatus(
    val hasGemma: Boolean,
    val hasEmbedFile: Boolean,
    val embedMissingVision: Boolean,
    val hasParakeet: Boolean,
) {
    val hasValidEmbed: Boolean get() = hasEmbedFile && !embedMissingVision
    val allReady: Boolean get() = hasGemma && hasValidEmbed && hasParakeet

    val missingLabels: List<String>
        get() = buildList {
            if (!hasGemma) add("Gemma 4 E4B")
            if (!hasValidEmbed) {
                add(
                    if (embedMissingVision) {
                        "EmbeddingGemma 2 (Text + Vision required)"
                    } else {
                        "EmbeddingGemma 2 (Text + Vision)"
                    },
                )
            }
            if (!hasParakeet) add("Parakeet TDT 0.6B v3")
        }
}

/**
 * Checks whether all three mandatory AI models (Gemma 4 E4B, Text + Vision EmbeddingGemma 2,
 * and Parakeet TDT 0.6B v3) are present on disk and compatible.
 */
fun checkRequiredModels(
    settings: AppSettings,
    embedSupportsVisionOverride: Boolean? = null,
): RequiredModelsStatus {
    val hasGemma = !settings.gemmaModelPath.isNullOrBlank() && java.io.File(settings.gemmaModelPath).isFile
    val hasEmbedFile = !settings.embeddingModelPath.isNullOrBlank() && java.io.File(settings.embeddingModelPath).isFile
    val hasParakeet = !settings.parakeetModelPath.isNullOrBlank() && java.io.File(settings.parakeetModelPath).isFile

    val embedMissingVision = if (!hasEmbedFile) {
        false
    } else if (embedSupportsVisionOverride != null) {
        !embedSupportsVisionOverride
    } else {
        val infoJson = settings.embeddingModelInfoJson
        if (!infoJson.isNullOrBlank() && infoJson.contains("\"supportsVision\":false")) {
            true
        } else {
            val lower = (settings.embeddingModelName ?: settings.embeddingModelPath).orEmpty().lowercase()
            lower.contains("text-270m") || lower.contains("text_270m")
        }
    }

    return RequiredModelsStatus(
        hasGemma = hasGemma,
        hasEmbedFile = hasEmbedFile,
        embedMissingVision = embedMissingVision,
        hasParakeet = hasParakeet,
    )
}

fun countUnindexedItems(
    items: List<TimelineItem>,
    settings: AppSettings,
    hasGemmaModel: Boolean = !settings.gemmaModelPath.isNullOrBlank() && java.io.File(settings.gemmaModelPath).exists(),
    hasEmbedModel: Boolean = !settings.embeddingModelPath.isNullOrBlank() && java.io.File(settings.embeddingModelPath).exists(),
    hasParakeetModel: Boolean = !settings.parakeetModelPath.isNullOrBlank() && java.io.File(settings.parakeetModelPath).exists(),
): Int = items.count { isItemUnindexed(it, settings, hasGemmaModel, hasEmbedModel, hasParakeetModel) }

data class TimelineChunk(
    val id: Long = 0L,
    val itemId: String,
    val chunkIndex: Int,
    val chunkText: String,
    val embedding: FloatArray,
    val modelSignature: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TimelineChunk) return false
        return id == other.id &&
            itemId == other.itemId &&
            chunkIndex == other.chunkIndex &&
            chunkText == other.chunkText &&
            embedding.contentEquals(other.embedding) &&
            modelSignature == other.modelSignature
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + itemId.hashCode()
        result = 31 * result + chunkIndex
        result = 31 * result + chunkText.hashCode()
        result = 31 * result + embedding.contentHashCode()
        result = 31 * result + modelSignature.hashCode()
        return result
    }
}

@Serializable
enum class SuggestionCategory(val label: String) {
    ACTION_ITEM("To-Do"),
    UPCOMING("Upcoming"),
    IDEA("Idea"),
    LOCATION("Place"),
    NOTE("Recall"),
}

data class TimelineSuggestion(
    val id: String,
    val category: SuggestionCategory,
    val title: String,
    val detail: String,
    val timeHint: String? = null,
    val locationHint: String? = null,
    val sourceItemIds: List<String> = emptyList(),
    val createdAtEpochMs: Long,
    val dismissed: Boolean = false,
    val dismissedAtEpochMs: Long? = null,
)

data class StoredChunkSummary(
    val itemId: String,
    val chunkIndex: Int,
    val chunkText: String,
    val embedding: FloatArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StoredChunkSummary) return false
        return itemId == other.itemId &&
            chunkIndex == other.chunkIndex &&
            chunkText == other.chunkText &&
            embedding.contentEquals(other.embedding)
    }

    override fun hashCode(): Int {
        var result = itemId.hashCode()
        result = 31 * result + chunkIndex
        result = 31 * result + chunkText.hashCode()
        result = 31 * result + embedding.contentHashCode()
        return result
    }
}

@Serializable
data class ChatTurn(
    val id: String,
    val userQuery: String,
    val timestampMs: Long,
    val answer: String,
    val keyPoints: List<String> = emptyList(),
    val datesOrTimes: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val citedItemIds: List<String> = emptyList(),
    val temporalLabel: String? = null,
    val usedSemanticSearch: Boolean = false,
    val statusNote: String? = null,
)

@Serializable
data class SavedChat(
    val id: String,
    val title: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val turns: List<ChatTurn> = emptyList(),
    val isStandalone: Boolean = false,
)

data class ActiveChatSession(
    val id: String,
    val title: String,
    val turns: List<ChatTurn> = emptyList(),
    val isSaved: Boolean = false,
    val isStandalone: Boolean = false,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val contextTokensUsed: Int = 0,
    val contextMaxTokens: Int = 3072,
    val isContextFull: Boolean = false,
)
