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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.ai.IndexingState
import uk.usyless.usysnap.ai.InspectedModelInfo
import uk.usyless.usysnap.ai.InspectedModelPayload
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
        settings
            .map { it.batteryStepSkipped to it.nativeKeyOffConfirmed }
            .distinctUntilChanged(),
        SnapScreenshotService.connectedFlow,
        refreshTick,
    ) { (batteryStepSkipped, nativeKeyOffConfirmed), _, _ ->
        SetupChecker.check(
            app,
            settings.value.copy(
                batteryStepSkipped = batteryStepSkipped,
                nativeKeyOffConfirmed = nativeKeyOffConfirmed,
            ),
        )
    }
        .flowOn(Dispatchers.IO)
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            SetupChecker.checkFastInitial(app, settings.value),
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

    private val modelInfoJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lazyInspectMutex = Mutex()
    private var settingsTabVisible = false
    private var lastLazyInspectAttemptGemmaKey: String? = null
    private var lastLazyInspectAttemptEmbedKey: String? = null

    init {
        viewModelScope.launch {
            settings.collect { current ->
                applyCachedModelInfo(current)
                if (settingsTabVisible) {
                    inspectMissingModelMetadataIfNeeded(current)
                }
            }
        }
    }

    fun setSettingsTabVisible(visible: Boolean) {
        val wasVisible = settingsTabVisible
        settingsTabVisible = visible
        if (visible && !wasVisible) {
            scanModelsDirectory()
            viewModelScope.launch {
                inspectMissingModelMetadataIfNeeded(settings.value)
            }
        }
    }

    private fun decodeCachedModelInfo(
        rawJson: String?,
        expectedPath: String?,
        expectedSignature: String?,
    ): InspectedModelInfo? {
        if (rawJson.isNullOrBlank() || expectedPath.isNullOrBlank()) return null
        val parsed = runCatching {
            modelInfoJson.decodeFromString<InspectedModelPayload>(rawJson).toDomain()
        }.getOrNull() ?: return null
        if (parsed.file.absolutePath != expectedPath) return null
        if (!expectedSignature.isNullOrBlank() && parsed.signature != expectedSignature) return null
        return parsed
    }

    private fun encodeModelInfo(info: InspectedModelInfo): String =
        modelInfoJson.encodeToString(InspectedModelPayload.from(info))

    private fun applyCachedModelInfo(current: AppSettings) {
        val gPath = current.gemmaModelPath
        if (gPath == null) {
            lastLazyInspectAttemptGemmaKey = null
            _gemmaModelInfo.value = null
        } else {
            val cached = decodeCachedModelInfo(current.gemmaModelInfoJson, gPath, current.gemmaModelSignature)
            if (cached != null) {
                _gemmaModelInfo.value = cached
            } else if (_gemmaModelInfo.value?.file?.absolutePath != gPath) {
                _gemmaModelInfo.value = null
            }
        }

        val ePath = current.embeddingModelPath
        if (ePath == null) {
            lastLazyInspectAttemptEmbedKey = null
            _embeddingModelInfo.value = null
        } else {
            val cached = decodeCachedModelInfo(current.embeddingModelInfoJson, ePath, current.embeddingModelSignature)
            if (cached != null) {
                _embeddingModelInfo.value = cached
            } else if (_embeddingModelInfo.value?.file?.absolutePath != ePath) {
                _embeddingModelInfo.value = null
            }
        }
    }

    private suspend fun inspectMissingModelMetadataIfNeeded(current: AppSettings) {
        lazyInspectMutex.withLock {
            if (indexingState.value.isRunning ||
                searchState.value.isSearching ||
                _modelImportState.value.isImporting
            ) {
                return
            }

            val gPath = current.gemmaModelPath
            if (gPath != null) {
                val gKey = "$gPath|${current.gemmaModelSignature.orEmpty()}"
                val exists = withContext(Dispatchers.IO) { File(gPath).exists() }
                if (!exists) {
                    _gemmaModelInfo.value = null
                } else {
                    val cached = decodeCachedModelInfo(
                        current.gemmaModelInfoJson,
                        gPath,
                        current.gemmaModelSignature,
                    )
                    if (cached != null) {
                        _gemmaModelInfo.value = cached
                    } else if (lastLazyInspectAttemptGemmaKey != gKey) {
                        lastLazyInspectAttemptGemmaKey = gKey
                        val inspected = runCatching {
                            container.aiWorkerClient.inspectModelInWorker(gPath, current.gemmaModelName)
                        }.getOrNull()
                        if (inspected != null && settings.value.gemmaModelPath == gPath) {
                            _gemmaModelInfo.value = inspected
                            container.settingsRepository.setGemmaModelInfoJson(encodeModelInfo(inspected))
                        }
                    }
                }
            }

            val ePath = current.embeddingModelPath
            if (ePath != null) {
                val eKey = "$ePath|${current.embeddingModelSignature.orEmpty()}"
                val exists = withContext(Dispatchers.IO) { File(ePath).exists() }
                if (!exists) {
                    _embeddingModelInfo.value = null
                } else {
                    val cached = decodeCachedModelInfo(
                        current.embeddingModelInfoJson,
                        ePath,
                        current.embeddingModelSignature,
                    )
                    if (cached != null) {
                        _embeddingModelInfo.value = cached
                    } else if (lastLazyInspectAttemptEmbedKey != eKey) {
                        lastLazyInspectAttemptEmbedKey = eKey
                        val inspected = runCatching {
                            container.aiWorkerClient.inspectModelInWorker(ePath, current.embeddingModelName)
                        }.getOrNull()
                        if (inspected != null && settings.value.embeddingModelPath == ePath) {
                            _embeddingModelInfo.value = inspected
                            container.settingsRepository.setEmbeddingModelInfoJson(encodeModelInfo(inspected))
                        }
                    }
                }
            }
        }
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
        if (settingsTabVisible) {
            scanModelsDirectory()
        }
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
        if (!SetupChecker.hasReadLogs(app)) {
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
        if (!SetupChecker.hasReadLogs(app)) {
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
        val encodedInfo = encodeModelInfo(info)
        when (slot) {
            ModelSlot.GEMMA_LLM -> {
                lastLazyInspectAttemptGemmaKey = "${info.file.absolutePath}|${info.signature}"
                _gemmaModelInfo.value = info
                container.settingsRepository.setGemmaModel(
                    path = info.file.absolutePath,
                    name = info.displayName,
                    signature = info.signature,
                    infoJson = encodedInfo,
                )
            }

            ModelSlot.EMBEDDING -> {
                lastLazyInspectAttemptEmbedKey = "${info.file.absolutePath}|${info.signature}"
                _embeddingModelInfo.value = info
                container.settingsRepository.setEmbeddingModel(
                    path = info.file.absolutePath,
                    name = info.displayName,
                    signature = info.signature,
                    infoJson = encodedInfo,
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

    fun previewRecordingPopup(
        offsetDp: Int = settings.value.popupVerticalOffsetDp,
        notifyIfUnavailable: Boolean = true,
    ) {
        val ok = SnapScreenshotService.showOverlayPreview(offsetDp)
        if (!ok && notifyIfUnavailable) {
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
        container.audioPlayer.stopAsync()
        if (!container.aiWorkerClient.indexingState.value.isRunning &&
            !searchState.value.isSearching
        ) {
            container.aiWorkerClient.shutdownWorkerNow()
        }
        super.onCleared()
    }
}
