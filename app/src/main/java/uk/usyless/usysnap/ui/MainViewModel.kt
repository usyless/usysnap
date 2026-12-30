package uk.usyless.usysnap.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.result.IntentSenderRequest
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.ai.IndexingState
import uk.usyless.usysnap.ai.InspectedModelInfo
import uk.usyless.usysnap.ai.ModelRuntimeStatus
import uk.usyless.usysnap.ai.ModelSlot
import uk.usyless.usysnap.ai.ModelStorageManager
import uk.usyless.usysnap.ai.SearchModePreference
import uk.usyless.usysnap.ai.TimelineSearchResult
import uk.usyless.usysnap.audio.AudioDeviceInspector
import uk.usyless.usysnap.audio.AudioHardwareCapabilities
import uk.usyless.usysnap.audio.LiveRecordingState
import uk.usyless.usysnap.audio.PlaybackState
import uk.usyless.usysnap.data.AcceleratorBackend
import uk.usyless.usysnap.data.ActiveChatSession
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.AudioEncodingOption
import uk.usyless.usysnap.data.AudioSourceOption
import uk.usyless.usysnap.data.ChannelModeOption
import uk.usyless.usysnap.data.SampleRateOption
import uk.usyless.usysnap.data.SavedChat
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineSuggestion
import uk.usyless.usysnap.snapkey.ListenerStatus
import uk.usyless.usysnap.snapkey.SnapKeyListenerService
import uk.usyless.usysnap.snapkey.SnapScreenshotService
import uk.usyless.usysnap.system.SetupChecker
import uk.usyless.usysnap.system.SetupStatus
import java.io.File

data class SearchUiState(
    val query: String = "",
    val modePreference: SearchModePreference = SearchModePreference.AUTO,
    val isSearching: Boolean = false,
    val isCancelling: Boolean = false,
    val progressMessage: String = "",
    val pendingUserQuery: String? = null,
    val result: TimelineSearchResult? = null,
    val textFilterMatchIds: Set<String>? = null,
)

data class ModelImportState(
    val activeSlot: ModelSlot? = null,
    val isImporting: Boolean = false,
    val copiedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val statusText: String = "",
) {
    val progress: Float
        get() = if (totalBytes > 0L) (copiedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class BackupTransferState(
    val isRunning: Boolean = false,
    val isExporting: Boolean = false,
    val statusText: String = "",
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as UsySnapApp
    private val container = app.container
    private val coordinator = container.mindSpaceCoordinator

    val settings: StateFlow<AppSettings> = coordinator.settings

    val listenerStatus: StateFlow<ListenerStatus> = SnapKeyListenerService.statusFlow
    val recordingState: StateFlow<LiveRecordingState> = container.audioRecorder.state
    val timelineItems: StateFlow<List<TimelineItem>> = coordinator.timelineItems
    val hasLoadedTimeline: StateFlow<Boolean> = coordinator.hasLoadedTimeline
    val suggestions: StateFlow<List<TimelineSuggestion>> = coordinator.suggestions
    val hiddenSuggestions: StateFlow<List<TimelineSuggestion>> = coordinator.hiddenSuggestions
    val savedChats: StateFlow<List<SavedChat>> = coordinator.savedChats
    val playbackState: StateFlow<PlaybackState> = coordinator.playbackState
    val indexingState: StateFlow<IndexingState> = coordinator.indexingState
    val modelRuntimeStatus: StateFlow<ModelRuntimeStatus> = coordinator.modelRuntimeStatus

    val searchState: StateFlow<SearchUiState> = coordinator.searchState
    val activeChat: StateFlow<ActiveChatSession?> = coordinator.activeChat
    val messages: SharedFlow<String> = coordinator.messages
    val openChatEvents: SharedFlow<Unit> = coordinator.openChatEvents

    private val _timelineFilter = MutableStateFlow(TimelineFilter.ALL)
    val timelineFilter: StateFlow<TimelineFilter> = _timelineFilter.asStateFlow()

    private val _galleryGridMode = MutableStateFlow(false)
    val galleryGridMode: StateFlow<Boolean> = _galleryGridMode.asStateFlow()

    private data class TimelineDisplayQuery(
        val items: List<TimelineItem>,
        val filter: TimelineFilter,
        val galleryGridMode: Boolean,
        val isTextFilterActive: Boolean,
        val textFilterMatchIds: Set<String>?,
        val settingsForUnindexed: AppSettings?,
    )

    val timelineDisplayState: StateFlow<TimelineDisplayState> = combine(
        timelineItems,
        settings,
        searchState,
        _timelineFilter,
        _galleryGridMode,
    ) { items, currentSettings, currentSearch, filter, gridMode ->
        val textFilterActive = currentSearch.modePreference == SearchModePreference.TEXT_ONLY &&
            currentSearch.query.isNotBlank()
        TimelineDisplayQuery(
            items = items,
            filter = filter,
            galleryGridMode = gridMode,
            isTextFilterActive = textFilterActive,
            textFilterMatchIds = if (textFilterActive) currentSearch.textFilterMatchIds else null,
            settingsForUnindexed = if (filter == TimelineFilter.UNINDEXED) currentSettings else null,
        )
    }
        .distinctUntilChanged()
        .map { query ->
            buildTimelineDisplayState(
                items = query.items,
                filter = query.filter,
                galleryGridMode = query.galleryGridMode,
                isTextFilterActive = query.isTextFilterActive,
                textFilterMatchIds = query.textFilterMatchIds,
                settings = query.settingsForUnindexed,
            )
        }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = buildTimelineDisplayState(
                items = timelineItems.value,
                filter = _timelineFilter.value,
                galleryGridMode = _galleryGridMode.value,
                isTextFilterActive = false,
                textFilterMatchIds = null,
                settings = null,
            ),
        )

    fun setTimelineFilter(filter: TimelineFilter) {
        _timelineFilter.value = filter
    }

    fun toggleGalleryGridMode() {
        _galleryGridMode.value = !_galleryGridMode.value
    }

    private val refreshTick = MutableStateFlow(0)

    val setupStatus: StateFlow<SetupStatus> = combine(
        settings,
        SnapScreenshotService.connectedFlow,
        refreshTick,
    ) { currentSettings, _, _ ->
        SetupChecker.check(app, currentSettings)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        SetupChecker.check(app, AppSettings()),
    )

    private val _hardwareCapabilities = MutableStateFlow(AudioDeviceInspector.inspect(app))
    val hardwareCapabilities: StateFlow<AudioHardwareCapabilities> = _hardwareCapabilities.asStateFlow()

    private val _modelImportState = MutableStateFlow(ModelImportState())
    val modelImportState: StateFlow<ModelImportState> = _modelImportState.asStateFlow()

    private val _backupTransferState = MutableStateFlow(BackupTransferState())
    val backupTransferState: StateFlow<BackupTransferState> = _backupTransferState.asStateFlow()

    private val _openTimelineEvents = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    val openTimelineEvents: SharedFlow<Unit> = _openTimelineEvents

    private val _gemmaModelInfo = MutableStateFlow<InspectedModelInfo?>(null)
    val gemmaModelInfo: StateFlow<InspectedModelInfo?> = _gemmaModelInfo.asStateFlow()

    private val _embeddingModelInfo = MutableStateFlow<InspectedModelInfo?>(null)
    val embeddingModelInfo: StateFlow<InspectedModelInfo?> = _embeddingModelInfo.asStateFlow()

    private val _availableModelFiles = MutableStateFlow<List<File>>(emptyList())
    val availableModelFiles: StateFlow<List<File>> = _availableModelFiles.asStateFlow()

    private var lastInspectedGemmaPath: String? = null
    private var lastInspectedEmbedPath: String? = null

    init {
        viewModelScope.launch {
            settings.collect { current ->
                val gPath = current.gemmaModelPath
                if (gPath != lastInspectedGemmaPath) {
                    lastInspectedGemmaPath = gPath
                    _gemmaModelInfo.value = if (gPath != null && File(gPath).exists()) {
                        runCatching {
                            container.aiWorkerClient.inspectModelInWorker(gPath, current.gemmaModelName)
                        }.getOrNull()
                    } else {
                        null
                    }
                }
                val ePath = current.embeddingModelPath
                if (ePath != lastInspectedEmbedPath) {
                    lastInspectedEmbedPath = ePath
                    _embeddingModelInfo.value = if (ePath != null && File(ePath).exists()) {
                        runCatching {
                            container.aiWorkerClient.inspectModelInWorker(ePath, current.embeddingModelName)
                        }.getOrNull()
                    } else {
                        null
                    }
                }
            }
        }
        scanModelsDirectory()
    }

    fun modelsDirectoryHint(): String = container.modelStorageManager.externalModelsPathHint()

    fun thumbFileFor(item: TimelineItem): File? = coordinator.thumbFileFor(item)

    fun localImageFileFor(item: TimelineItem): File? = coordinator.localImageFileFor(item)

    fun requestOpenTimelineTab() {
        _openTimelineEvents.tryEmit(Unit)
    }

    fun importGalleryPhotos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val imported = container.timelineRepository.addImportedPhotos(uris)
            if (imported.isEmpty()) {
                coordinator.showMessage("Could not import selected photo(s).")
            } else if (imported.size == 1) {
                coordinator.showMessage("Photo added to Timeline")
            } else {
                coordinator.showMessage("Added ${imported.size} photos to Timeline")
            }
        }
    }

    fun addTextNote(title: String?, body: String) {
        if (body.isBlank()) return
        viewModelScope.launch {
            val added = container.timelineRepository.addTextNote(title, body)
            if (added != null) {
                coordinator.showMessage("Note added to Timeline")
            }
        }
    }

    // --- Global Data Backup Export / Import ---

    fun exportAllData(destinationUri: Uri) {
        if (_backupTransferState.value.isRunning) {
            coordinator.showMessage("A backup operation is already running.")
            return
        }
        viewModelScope.launch {
            _backupTransferState.value = BackupTransferState(
                isRunning = true,
                isExporting = true,
                statusText = "Starting export…",
            )
            runCatching {
                container.dataBackupManager.exportToUri(destinationUri) { progress ->
                    _backupTransferState.value = _backupTransferState.value.copy(statusText = progress)
                }
            }.onSuccess { summary ->
                _backupTransferState.value = BackupTransferState()
                coordinator.showMessage(
                    "Exported ${summary.itemCount} items, ${summary.mediaFileCount} media files, ${summary.savedChatCount} chats.",
                )
            }.onFailure { err ->
                _backupTransferState.value = BackupTransferState()
                coordinator.showMessage("Export failed: ${err.message ?: err.javaClass.simpleName}")
            }
        }
    }

    fun importAllData(sourceUri: Uri) {
        if (_backupTransferState.value.isRunning) {
            coordinator.showMessage("A backup operation is already running.")
            return
        }
        if (indexingState.value.isRunning || searchState.value.isSearching || recordingState.value.isRecording) {
            coordinator.showMessage("Stop active recording, indexing, or search before importing a backup.")
            return
        }
        viewModelScope.launch {
            _backupTransferState.value = BackupTransferState(
                isRunning = true,
                isExporting = false,
                statusText = "Stopping AI worker…",
            )
            container.audioPlayer.stop()
            container.aiWorkerClient.shutdownWorkerAndWait()
            _backupTransferState.value = _backupTransferState.value.copy(
                statusText = "Preparing restore…",
            )
            runCatching {
                container.dataBackupManager.importFromUri(sourceUri) { progress ->
                    _backupTransferState.value = _backupTransferState.value.copy(statusText = progress)
                }
            }.onSuccess { summary ->
                _backupTransferState.value = BackupTransferState()
                coordinator.resetSearchForModelChange()
                refreshSystemState()
                coordinator.showMessage(
                    "Restored ${summary.itemCount} items, ${summary.savedChatCount} chats, and settings.",
                )
            }.onFailure { err ->
                _backupTransferState.value = BackupTransferState()
                coordinator.showMessage("Import failed: ${err.message ?: err.javaClass.simpleName}")
            }
        }
    }

    // --- Indexing Reminder Settings ---

    fun setIndexingReminderEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setIndexingReminderEnabled(enabled) }
    }

    fun setIndexingReminderIntervalHours(hours: Int) {
        viewModelScope.launch { container.settingsRepository.setIndexingReminderIntervalHours(hours) }
    }

    fun setIndexingReminderWindow(startHour: Int, endHour: Int) {
        viewModelScope.launch { container.settingsRepository.setIndexingReminderWindow(startHour, endHour) }
    }

    fun refreshSystemState() {
        refreshTick.value += 1
        _hardwareCapabilities.value = AudioDeviceInspector.inspect(app)
        scanModelsDirectory()
        viewModelScope.launch {
            container.timelineRepository.load(recoverInterrupted = !indexingState.value.isRunning)
        }
    }

    fun scanModelsDirectory() {
        viewModelScope.launch {
            _availableModelFiles.value = container.modelStorageManager.scanAvailableModels()
        }
    }

    // --- Snap Key Listener & Capture ---

    fun startListener() {
        val status = SetupChecker.check(app, settings.value)
        if (!status.hasReadLogs) {
            coordinator.showMessage("Grant READ_LOGS via ADB first.")
            return
        }
        viewModelScope.launch {
            container.settingsRepository.setListenerDesired(true)
            SnapKeyListenerService.start(app)
        }
    }

    fun stopListener() {
        viewModelScope.launch {
            container.settingsRepository.setListenerDesired(false)
            SnapKeyListenerService.stop(app)
        }
    }

    fun restartListener() {
        val status = SetupChecker.check(app, settings.value)
        if (!status.hasReadLogs) {
            coordinator.showMessage("Grant READ_LOGS via ADB first.")
            return
        }
        viewModelScope.launch {
            SnapKeyListenerService.stop(app)
            delay(350L)
            container.settingsRepository.setListenerDesired(true)
            SnapKeyListenerService.start(app)
            coordinator.showMessage("Listener restarted")
        }
    }

    fun testScreenshot() {
        viewModelScope.launch {
            val ok = container.screenshotWorkflowController.triggerScreenshot()
            if (!ok) {
                coordinator.showMessage("Enable UsySnap Screenshot & Edge Pill in Accessibility settings first.")
            }
        }
    }

    fun startTestRecording() {
        viewModelScope.launch {
            container.audioPlayer.stop()
            val ok = container.audioRecorder.start(settings.value)
            if (!ok) {
                coordinator.showMessage(container.audioRecorder.state.value.lastError ?: "Could not start recording.")
            }
        }
    }

    fun stopTestRecording() {
        viewModelScope.launch {
            val saved = container.audioRecorder.stopAndSave()
            if (saved != null) {
                val secs = "%.1fs".format(saved.durationMs / 1000.0)
                coordinator.showMessage("Saved voice note ($secs)")
            }
        }
    }

    fun stopActiveRecording() {
        if (listenerStatus.value.isRunning) {
            SnapKeyListenerService.stopActiveRecording(app)
        } else {
            stopTestRecording()
        }
    }

    // --- Timeline Playback & Item Actions ---

    fun togglePlay(item: TimelineItem) = coordinator.togglePlay(item)

    fun seekPlay(item: TimelineItem, fraction: Float) = coordinator.seekPlay(item, fraction)

    fun renameItem(item: TimelineItem, newTitle: String) = coordinator.renameItem(item, newTitle)

    fun removeItemFromTimeline(item: TimelineItem) = coordinator.removeItemFromTimeline(item)

    fun removeItemsFromTimeline(items: List<TimelineItem>) = coordinator.removeItemsFromTimeline(items)

    fun prepareTrashScreenshotsRequest(items: List<TimelineItem>): IntentSenderRequest? =
        coordinator.prepareTrashScreenshotsRequest(items)

    fun onTrashRequestResult(approved: Boolean) = coordinator.onTrashRequestResult(approved)

    fun buildShareIntent(item: TimelineItem): Intent? = coordinator.buildShareIntent(item)

    fun buildMultiShareIntent(items: List<TimelineItem>): Intent? = coordinator.buildMultiShareIntent(items)

    fun dismissSuggestion(suggestionId: String) = coordinator.dismissSuggestion(suggestionId)

    // --- Manual Indexing (Zero background work) ---

    fun toggleIndexing(forceSuggestionsRefresh: Boolean = false) =
        coordinator.toggleIndexingOrInsights(forceSuggestionsRefresh = forceSuggestionsRefresh)

    // --- Search & Chat Delegations ---

    fun updateSearchQuery(newQuery: String) = coordinator.updateSearchQuery(newQuery)

    fun setSearchModePreference(pref: SearchModePreference) = coordinator.setSearchModePreference(pref)

    fun submitSearch(
        explicitQuery: String? = null,
        explicitMode: SearchModePreference? = null,
        continueActiveChat: Boolean = false,
    ) = coordinator.submitSearch(explicitQuery, explicitMode, continueActiveChat)

    fun cancelSearch() = coordinator.cancelSearch()

    fun clearSearch() = coordinator.clearSearch()

    fun unloadWarmModels() = coordinator.unloadWarmModels()

    // --- Model Selection & Purge-on-Change ---

    fun importModelFromUri(uri: Uri, slot: ModelSlot) {
        if (_modelImportState.value.isImporting) {
            coordinator.showMessage("Another model import is already in progress.")
            return
        }
        if (indexingState.value.isRunning || searchState.value.isSearching) {
            coordinator.showMessage("Stop indexing or wait for search before changing models.")
            return
        }
        viewModelScope.launch {
            _modelImportState.value = ModelImportState(
                activeSlot = slot,
                isImporting = true,
                statusText = "Copying ${slot.label} into app storage…",
            )
            val stagedResult = container.modelStorageManager.copyModelUriToStaging(uri, slot) { copied, total ->
                _modelImportState.value = _modelImportState.value.copy(
                    copiedBytes = copied,
                    totalBytes = total,
                )
            }
            val (stagedFile, displayName) = stagedResult.getOrElse { err ->
                _modelImportState.value = ModelImportState()
                coordinator.showMessage(err.message ?: "Failed to copy model file")
                return@launch
            }

            _modelImportState.value = _modelImportState.value.copy(
                statusText = "Validating ${slot.label} in isolated :ai worker…",
            )
            val inspected = runCatching {
                container.aiWorkerClient.inspectModelInWorker(stagedFile.absolutePath, displayName)
            }.getOrElse { err ->
                stagedFile.delete()
                _modelImportState.value = ModelImportState()
                coordinator.showMessage("Validation failed: ${err.message ?: err.javaClass.simpleName}")
                return@launch
            }
            if (inspected == null) {
                stagedFile.delete()
                _modelImportState.value = ModelImportState()
                coordinator.showMessage("Could not read .litertlm model metadata.")
                return@launch
            }

            val finalized = container.modelStorageManager.finalizeStagedModel(
                stagedFile = stagedFile,
                finalDisplayName = displayName,
                slot = slot,
                inspected = inspected,
            )
            _modelImportState.value = ModelImportState()
            finalized.onSuccess { info ->
                val deletedOriginal = if (settings.value.deleteOriginalModelAfterImport) {
                    container.modelStorageManager.deleteOriginalDocumentIfSupported(uri)
                } else {
                    false
                }
                applyNewModelAndPurge(
                    slot = slot,
                    info = info,
                    extraSuffix = if (deletedOriginal) " Original download removed." else "",
                )
            }.onFailure { err ->
                coordinator.showMessage(err.message ?: "Failed to import model")
            }
        }
    }

    fun selectScannedModel(file: File, slot: ModelSlot) {
        if (indexingState.value.isRunning || searchState.value.isSearching) {
            coordinator.showMessage("Stop indexing or wait for search before changing models.")
            return
        }
        viewModelScope.launch {
            val displayName = file.name.substringAfter("${slot.prefix}__", file.name)
            val inspected = runCatching {
                container.aiWorkerClient.inspectModelInWorker(file.absolutePath, displayName)
            }.getOrElse { err ->
                coordinator.showMessage("Validation failed: ${err.message ?: err.javaClass.simpleName}")
                return@launch
            }
            if (inspected == null) {
                coordinator.showMessage("Could not inspect model file.")
                return@launch
            }
            container.modelStorageManager.validateForSlot(slot, inspected)?.let { validationError ->
                coordinator.showMessage(validationError)
                return@launch
            }
            applyNewModelAndPurge(slot, inspected)
        }
    }

    private suspend fun applyNewModelAndPurge(
        slot: ModelSlot,
        info: InspectedModelInfo,
        extraSuffix: String = "",
    ) {
        val current = settings.value
        val previousSig = when (slot) {
            ModelSlot.GEMMA_LLM -> current.gemmaModelSignature
            ModelSlot.EMBEDDING -> current.embeddingModelSignature
        }

        container.aiWorkerClient.shutdownWorkerAndWait()
        when (slot) {
            ModelSlot.GEMMA_LLM -> {
                lastInspectedGemmaPath = info.file.absolutePath
                _gemmaModelInfo.value = info
                container.settingsRepository.setGemmaModel(
                    path = info.file.absolutePath,
                    name = info.displayName,
                    signature = info.signature,
                )
            }

            ModelSlot.EMBEDDING -> {
                lastInspectedEmbedPath = info.file.absolutePath
                _embeddingModelInfo.value = info
                container.settingsRepository.setEmbeddingModel(
                    path = info.file.absolutePath,
                    name = info.displayName,
                    signature = info.signature,
                )
                val recommendedBackend = if (ModelStorageManager.prefersNpuBackend(info.displayName, info.textBackends)) {
                    AcceleratorBackend.NPU
                } else {
                    AcceleratorBackend.GPU
                }
                if (previousSig != info.signature || recommendedBackend == AcceleratorBackend.NPU) {
                    container.settingsRepository.setEmbeddingBackend(recommendedBackend)
                }
            }
        }

        // Purge entire index whenever a model changes so everything is recreated cleanly
        if (previousSig != info.signature) {
            container.timelineRepository.purgeAllAiIndex()
            coordinator.resetSearchForModelChange()
            coordinator.showMessage("${slot.label} updated — AI index purged and ready to recreate.$extraSuffix")
        } else {
            coordinator.showMessage("${slot.label} ready (${info.displayName}).$extraSuffix")
        }
        scanModelsDirectory()
    }

    fun clearModel(slot: ModelSlot) {
        if (indexingState.value.isRunning || searchState.value.isSearching) {
            coordinator.showMessage("Stop active AI work first.")
            return
        }
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerAndWait()
            when (slot) {
                ModelSlot.GEMMA_LLM -> container.settingsRepository.setGemmaModel(null, null, null)
                ModelSlot.EMBEDDING -> container.settingsRepository.setEmbeddingModel(null, null, null)
            }
            container.timelineRepository.purgeAllAiIndex()
            coordinator.resetSearchForModelChange()
            coordinator.showMessage("${slot.label} cleared and AI index purged.")
        }
    }

    fun purgeAiIndexManually() {
        if (indexingState.value.isRunning || searchState.value.isSearching) {
            coordinator.showMessage("Stop active AI work first.")
            return
        }
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerAndWait()
            container.timelineRepository.purgeAllAiIndex()
            coordinator.resetSearchForModelChange()
            coordinator.showMessage("AI index, embeddings, and suggestions purged.")
        }
    }

    fun setGemmaBackend(backend: AcceleratorBackend) {
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerNow()
            container.settingsRepository.setGemmaBackend(backend)
        }
    }

    fun setEmbeddingBackend(backend: AcceleratorBackend) {
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerNow()
            container.settingsRepository.setEmbeddingBackend(backend)
        }
    }

    fun setTranscriptionLanguage(language: String) {
        viewModelScope.launch { container.settingsRepository.setTranscriptionLanguage(language) }
    }

    fun setDeleteOriginalModelAfterImport(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setDeleteOriginalModelAfterImport(enabled) }
    }

    // --- Existing Audio & Snap Key Settings ---

    fun setAudioSource(source: AudioSourceOption) {
        viewModelScope.launch { container.settingsRepository.setAudioSource(source) }
    }

    fun setSampleRate(rate: SampleRateOption) {
        viewModelScope.launch { container.settingsRepository.setSampleRate(rate) }
    }

    fun setEncoding(encoding: AudioEncodingOption) {
        viewModelScope.launch { container.settingsRepository.setEncoding(encoding) }
    }

    fun setChannelMode(mode: ChannelModeOption) {
        viewModelScope.launch { container.settingsRepository.setChannelMode(mode) }
    }

    fun setPreferredInputDevice(deviceId: Int?) {
        viewModelScope.launch { container.settingsRepository.setPreferredInputDeviceId(deviceId) }
    }

    fun setHoldThresholdMs(ms: Long) {
        viewModelScope.launch { container.settingsRepository.setHoldThresholdMs(ms) }
    }

    fun setMultiPressWindowMs(ms: Long) {
        viewModelScope.launch { container.settingsRepository.setMultiPressWindowMs(ms) }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setHapticsEnabled(enabled) }
    }

    fun setRecordingPopupEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setRecordingPopupEnabled(enabled) }
    }

    fun setPopupVerticalOffsetDp(offsetDp: Int) {
        SnapScreenshotService.updateOverlayOffset(offsetDp)
        viewModelScope.launch { container.settingsRepository.setPopupVerticalOffsetDp(offsetDp) }
    }

    fun setAlsoSaveTimelineScreenshotsToGallery(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setAlsoSaveTimelineScreenshotsToGallery(enabled) }
    }

    fun previewRecordingPopup(offsetDp: Int = settings.value.popupVerticalOffsetDp) {
        val ok = SnapScreenshotService.showOverlayPreview(offsetDp)
        if (!ok) {
            coordinator.showMessage("Enable UsySnap Accessibility Service first to preview the edge popup.")
        }
    }

    fun setNativeKeyOffConfirmed(confirmed: Boolean) {
        viewModelScope.launch { container.settingsRepository.setNativeKeyOffConfirmed(confirmed) }
    }

    fun setBatteryStepSkipped(skipped: Boolean) {
        viewModelScope.launch { container.settingsRepository.setBatteryStepSkipped(skipped) }
    }

    fun showMessage(text: String) = coordinator.showMessage(text)

    override fun onCleared() {
        viewModelScope.launch {
            container.audioPlayer.stop()
            container.aiWorkerClient.shutdownWorkerNow()
        }
        super.onCleared()
    }
}
