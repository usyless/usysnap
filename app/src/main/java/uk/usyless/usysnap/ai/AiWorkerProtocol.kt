package uk.usyless.usysnap.ai

import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.ModelType
import kotlinx.serialization.Serializable
import uk.usyless.usysnap.data.AcceleratorBackend
import uk.usyless.usysnap.data.AppSettings
import java.io.File

/**
 * IPC message codes and lightweight JSON payloads exchanged between the main UI/listener process
 * and the isolated `:ai` worker process (`AiWorkerService`).
 */
object AiWorkerProtocol {
    // Client -> :ai worker
    const val MSG_START_INDEXING = 1
    const val MSG_STOP_INDEXING = 2
    const val MSG_RUN_SEARCH = 3
    const val MSG_INSPECT_MODEL = 4
    const val MSG_SHUTDOWN = 5
    const val MSG_CANCEL_SEARCH = 6
    const val MSG_SYNC_STATE = 7

    // :ai worker -> Client
    const val MSG_INDEX_STATE = 101
    const val MSG_RUNTIME_STATUS = 102
    const val MSG_TIMELINE_UPDATED = 103
    const val MSG_SEARCH_PROGRESS = 104
    const val MSG_SEARCH_RESULT = 105
    const val MSG_INSPECT_RESULT = 106
    const val MSG_WORKER_ERROR = 107
    const val MSG_SEARCH_CANCELLED = 108
    const val MSG_SHUTDOWN_ACK = 109

    const val KEY_PAYLOAD_JSON = "payload_json"
    const val KEY_REQUEST_ID = "request_id"
}

@Serializable
data class AiSettingsPayload(
    val gemmaModelPath: String? = null,
    val gemmaModelName: String? = null,
    val gemmaModelSignature: String? = null,
    val gemmaBackend: AcceleratorBackend = AcceleratorBackend.GPU,
    val embeddingModelPath: String? = null,
    val embeddingModelName: String? = null,
    val embeddingModelSignature: String? = null,
    val embeddingBackend: AcceleratorBackend = AcceleratorBackend.GPU,
    val parakeetModelPath: String? = null,
    val parakeetModelName: String? = null,
    val parakeetModelSignature: String? = null,
    val parakeetBackend: AcceleratorBackend = AcceleratorBackend.NPU,
    val transcriptionLanguage: String = "English",
) {
    fun toAppSettings(): AppSettings = AppSettings(
        gemmaModelPath = gemmaModelPath,
        gemmaModelName = gemmaModelName,
        gemmaModelSignature = gemmaModelSignature,
        gemmaBackend = gemmaBackend,
        embeddingModelPath = embeddingModelPath,
        embeddingModelName = embeddingModelName,
        embeddingModelSignature = embeddingModelSignature,
        embeddingBackend = embeddingBackend,
        parakeetModelPath = parakeetModelPath,
        parakeetModelName = parakeetModelName,
        parakeetModelSignature = parakeetModelSignature,
        parakeetBackend = parakeetBackend,
        transcriptionLanguage = transcriptionLanguage,
    )

    companion object {
        fun from(settings: AppSettings): AiSettingsPayload = AiSettingsPayload(
            gemmaModelPath = settings.gemmaModelPath,
            gemmaModelName = settings.gemmaModelName,
            gemmaModelSignature = settings.gemmaModelSignature,
            gemmaBackend = settings.gemmaBackend,
            embeddingModelPath = settings.embeddingModelPath,
            embeddingModelName = settings.embeddingModelName,
            embeddingModelSignature = settings.embeddingModelSignature,
            embeddingBackend = settings.embeddingBackend,
            parakeetModelPath = settings.parakeetModelPath,
            parakeetModelName = settings.parakeetModelName,
            parakeetModelSignature = settings.parakeetModelSignature,
            parakeetBackend = settings.parakeetBackend,
            transcriptionLanguage = settings.transcriptionLanguage,
        )
    }
}

@Serializable
data class StartIndexingPayload(
    val settings: AiSettingsPayload,
    val forceSuggestionsRefresh: Boolean = false,
)

@Serializable
data class ChatTurnContextWire(
    val userQuery: String,
    val answer: String,
    val citedItemIds: List<String> = emptyList(),
)

@Serializable
data class RunSearchPayload(
    val query: String,
    val modePreference: SearchModePreference,
    val settings: AiSettingsPayload,
    val chatSessionId: String? = null,
    val priorTurns: List<ChatTurnContextWire> = emptyList(),
)

@Serializable
data class InspectModelPayload(
    val modelPath: String,
    val displayNameOverride: String? = null,
)

@Serializable
data class IndexingStatePayload(
    val isRunning: Boolean,
    val isCancelling: Boolean = false,
    val phase: IndexingPhase,
    val completedCount: Int,
    val totalCount: Int,
    val currentDetail: String,
    val lastError: String? = null,
    val lastCompletedAtMs: Long = 0L,
) {
    fun toDomain(): IndexingState = IndexingState(
        isRunning = isRunning,
        isCancelling = isCancelling,
        phase = phase,
        completedCount = completedCount,
        totalCount = totalCount,
        currentDetail = currentDetail,
        lastError = lastError,
        lastCompletedAtMs = lastCompletedAtMs,
    )

    companion object {
        fun from(s: IndexingState): IndexingStatePayload = IndexingStatePayload(
            isRunning = s.isRunning,
            isCancelling = s.isCancelling,
            phase = s.phase,
            completedCount = s.completedCount,
            totalCount = s.totalCount,
            currentDetail = s.currentDetail,
            lastError = s.lastError,
            lastCompletedAtMs = s.lastCompletedAtMs,
        )
    }
}

@Serializable
data class RuntimeStatusPayload(
    val loadedModel: LoadedModelKind,
    val activeBackend: AcceleratorBackend? = null,
    val busyReason: String? = null,
) {
    fun toDomain(): ModelRuntimeStatus = ModelRuntimeStatus(
        loadedModel = loadedModel,
        activeBackend = activeBackend,
        busyReason = busyReason,
    )

    companion object {
        fun from(s: ModelRuntimeStatus): RuntimeStatusPayload = RuntimeStatusPayload(
            loadedModel = s.loadedModel,
            activeBackend = s.activeBackend,
            busyReason = s.busyReason,
        )
    }
}

@Serializable
data class SearchHitWire(
    val itemId: String,
    val score: Float,
    val bestSnippet: String? = null,
)

@Serializable
data class StructuredAnswerWire(
    val answer: String,
    val keyPoints: List<String> = emptyList(),
    val datesOrTimes: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val citedItemIds: List<String> = emptyList(),
)

@Serializable
data class SearchResultPayload(
    val query: String,
    val mode: ResolvedSearchMode,
    val temporalLabel: String? = null,
    val usedSemanticSearch: Boolean = false,
    val hits: List<SearchHitWire> = emptyList(),
    val structuredAnswer: StructuredAnswerWire? = null,
    val statusNote: String? = null,
    val contextTokensUsed: Int = 0,
    val contextMaxTokens: Int = LiteRtModelManager.UNIFIED_MAX_TOKENS,
    val contextLimitReached: Boolean = false,
)

@Serializable
data class InspectedModelPayload(
    val filePath: String,
    val displayName: String,
    val fileSizeBytes: Long,
    val signature: String,
    val modelTypeName: String,
    val supportsText: Boolean,
    val supportsVision: Boolean,
    val supportsAudio: Boolean,
    val embeddingDimension: Int? = null,
    val textBackendNames: List<String> = emptyList(),
    val isParakeetAsr: Boolean = false,
    val detailSummary: String? = null,
    val error: String? = null,
) {
    fun toDomain(): InspectedModelInfo = InspectedModelInfo(
        file = File(filePath),
        displayName = displayName,
        fileSizeBytes = fileSizeBytes,
        signature = signature,
        modelType = runCatching { ModelType.valueOf(modelTypeName) }.getOrDefault(ModelType.UNKNOWN),
        supportsText = supportsText,
        supportsVision = supportsVision,
        supportsAudio = supportsAudio,
        embeddingDimension = embeddingDimension,
        textBackends = textBackendNames.mapNotNull { runCatching { BackendType.valueOf(it) }.getOrNull() },
        isParakeetAsr = isParakeetAsr,
        detailSummary = detailSummary,
        error = error,
    )

    companion object {
        fun from(info: InspectedModelInfo): InspectedModelPayload = InspectedModelPayload(
            filePath = info.file.absolutePath,
            displayName = info.displayName,
            fileSizeBytes = info.fileSizeBytes,
            signature = info.signature,
            modelTypeName = info.modelType.name,
            supportsText = info.supportsText,
            supportsVision = info.supportsVision,
            supportsAudio = info.supportsAudio,
            embeddingDimension = info.embeddingDimension,
            textBackendNames = info.textBackends.map { it.name },
            isParakeetAsr = info.isParakeetAsr,
            detailSummary = info.detailSummary,
            error = info.error,
        )
    }
}
