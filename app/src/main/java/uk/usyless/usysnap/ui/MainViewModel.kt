package uk.usyless.usysnap.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.result.IntentSenderRequest
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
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
    val pendingOpenChatSessionId: StateFlow<String?> = coordinator.pendingOpenChatSessionId

    fun consumePendingOpenChat(sessionId: String) = coordinator.consumePendingOpenChat(sessionId)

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

    val modelImportState: StateFlow<ModelImportState> = coordinator.modelImportState
    val backupTransferState: StateFlow<BackupTransferState> = coordinator.backupTransferState

    private val testMicMutex = Mutex()
    @Volatile
    private var testMicHeld = false
    @Volatile
    private var testMicGeneration = 0L

    private val _pendingOpenTimelineTab = MutableStateFlow(false)
    val pendingOpenTimelineTab: StateFlow<Boolean> = _pendingOpenTimelineTab.asStateFlow()

    private val _gemmaModelInfo = MutableStateFlow<InspectedModelInfo?>(null)
    val gemmaModelInfo: StateFlow<InspectedModelInfo?> = _gemmaModelInfo.asStateFlow()

    private val _embeddingModelInfo = MutableStateFlow<InspectedModelInfo?>(null)
    val embeddingModelInfo: StateFlow<InspectedModelInfo?> = _embeddingModelInfo.asStateFlow()

    private val _parakeetModelInfo = MutableStateFlow<InspectedModelInfo?>(null)
    val parakeetModelInfo: StateFlow<InspectedModelInfo?> = _parakeetModelInfo.asStateFlow()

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
    private var lastLazyInspectAttemptParakeetKey: String? = null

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

        val pPath = current.parakeetModelPath
        if (pPath == null) {
            lastLazyInspectAttemptParakeetKey = null
            _parakeetModelInfo.value = null
        } else {
            val cached = decodeCachedModelInfo(current.parakeetModelInfoJson, pPath, current.parakeetModelSignature)
            if (cached != null) {
                _parakeetModelInfo.value = cached
            } else if (_parakeetModelInfo.value?.file?.absolutePath != pPath) {
                _parakeetModelInfo.value = null
            }
        }
    }

    private suspend fun inspectMissingModelMetadataIfNeeded(current: AppSettings) {
        lazyInspectMutex.withLock {
            if (indexingState.value.isRunning ||
                searchState.value.isSearching ||
                coordinator.isMaintenanceRunning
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
                        val inspected = try {
                            container.aiWorkerClient.inspectModelInWorker(gPath, current.gemmaModelName)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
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
                        val inspected = try {
                            container.aiWorkerClient.inspectModelInWorker(ePath, current.embeddingModelName)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        if (inspected != null && settings.value.embeddingModelPath == ePath) {
                            _embeddingModelInfo.value = inspected
                            container.settingsRepository.setEmbeddingModelInfoJson(encodeModelInfo(inspected))
                        }
                    }
                }
            }

            val pPath = current.parakeetModelPath
            if (pPath != null) {
                val pKey = "$pPath|${current.parakeetModelSignature.orEmpty()}"
                val exists = withContext(Dispatchers.IO) { File(pPath).exists() }
                if (!exists) {
                    _parakeetModelInfo.value = null
                } else {
                    val cached = decodeCachedModelInfo(
                        current.parakeetModelInfoJson,
                        pPath,
                        current.parakeetModelSignature,
                    )
                    if (cached != null) {
                        _parakeetModelInfo.value = cached
                    } else if (lastLazyInspectAttemptParakeetKey != pKey) {
                        lastLazyInspectAttemptParakeetKey = pKey
                        val inspected = try {
                            container.aiWorkerClient.inspectModelInWorker(pPath, current.parakeetModelName)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        if (inspected != null && settings.value.parakeetModelPath == pPath) {
                            _parakeetModelInfo.value = inspected
                            container.settingsRepository.setParakeetModelInfoJson(encodeModelInfo(inspected))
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
        _pendingOpenTimelineTab.value = true
    }

    fun consumeOpenTimelineTab() {
        _pendingOpenTimelineTab.value = false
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
        if (!coordinator.tryAcquireMaintenanceLock()) {
            coordinator.showMessage("Another backup or model operation is already running.")
            return
        }
        // Run on process-scoped appScope so rotating or backing out of MainActivity never aborts I/O
        app.appScope.launch {
            coordinator.updateBackupTransferState {
                BackupTransferState(
                    isRunning = true,
                    isExporting = true,
                    statusText = "Starting export…",
                )
            }
            try {
                val summary = container.dataBackupManager.exportToUri(destinationUri) { progress ->
                    coordinator.updateBackupTransferState { it.copy(statusText = progress) }
                }
                coordinator.showMessage(
                    "Exported ${summary.itemCount} items, ${summary.mediaFileCount} media files, ${summary.savedChatCount} chats.",
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                coordinator.showMessage("Export failed: ${err.message ?: err.javaClass.simpleName}")
            } finally {
                coordinator.updateBackupTransferState { BackupTransferState() }
                coordinator.releaseMaintenanceLock()
            }
        }
    }

    fun importAllData(sourceUri: Uri) {
        if (indexingState.value.isRunning || searchState.value.isSearching || recordingState.value.isRecording) {
            coordinator.showMessage("Stop active recording, indexing, or search before importing a backup.")
            return
        }
        if (!coordinator.tryAcquireMaintenanceLock()) {
            coordinator.showMessage("Another backup or model operation is already running.")
            return
        }
        // Run on process-scoped appScope so exiting MainActivity mid-restore never leaves partial state
        app.appScope.launch {
            coordinator.updateBackupTransferState {
                BackupTransferState(
                    isRunning = true,
                    isExporting = false,
                    statusText = "Stopping AI worker…",
                )
            }
            try {
                container.audioPlayer.stop()
                container.aiWorkerClient.shutdownWorkerAndWait()
                coordinator.updateBackupTransferState { it.copy(statusText = "Preparing restore…") }
                val summary = container.dataBackupManager.importFromUri(sourceUri) { progress ->
                    coordinator.updateBackupTransferState { it.copy(statusText = progress) }
                }
                coordinator.resetSearchForModelChange()
                refreshSystemState()
                coordinator.showMessage(
                    "Restored ${summary.itemCount} items, ${summary.savedChatCount} chats, and settings.",
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                coordinator.showMessage("Import failed: ${err.message ?: err.javaClass.simpleName}")
            } finally {
                coordinator.updateBackupTransferState { BackupTransferState() }
                coordinator.releaseMaintenanceLock()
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
            val aiBusy = indexingState.value.isRunning || container.aiWorkerClient.isAiProcessRunning()
            container.timelineRepository.load(recoverInterrupted = !aiBusy)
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
            runCatching {
                SnapKeyListenerService.start(app)
            }.onFailure {
                coordinator.showMessage("Return to UsySnap to start the Snap Key listener.")
            }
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
            val started = runCatching {
                SnapKeyListenerService.start(app)
                true
            }.getOrDefault(false)
            if (started) {
                coordinator.showMessage("Listener restarted")
            } else {
                coordinator.showMessage("Return to UsySnap to finish restarting the listener.")
            }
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
        testMicHeld = true
        val gen = ++testMicGeneration
        viewModelScope.launch {
            testMicMutex.withLock {
                if (!testMicHeld || gen != testMicGeneration) return@withLock
                container.audioPlayer.stop()
                if (!testMicHeld || gen != testMicGeneration) return@withLock
                val ok = container.audioRecorder.start(settings.value)
                if (!ok) {
                    testMicHeld = false
                    coordinator.showMessage(container.audioRecorder.state.value.lastError ?: "Could not start recording.")
                }
            }
        }
    }

    fun stopTestRecording() {
        testMicHeld = false
        testMicGeneration += 1
        // Use appScope so releasing the pill during Activity/ViewModel teardown still saves & releases AudioRecord
        app.appScope.launch {
            testMicMutex.withLock {
                val saved = container.audioRecorder.stopAndSave()
                if (saved != null) {
                    val secs = "%.1fs".format(saved.durationMs / 1000.0)
                    coordinator.showMessage("Saved voice note ($secs)")
                }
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
        if (indexingState.value.isRunning || searchState.value.isSearching) {
            coordinator.showMessage("Stop indexing or wait for search before changing models.")
            return
        }
        if (!coordinator.tryAcquireMaintenanceLock()) {
            coordinator.showMessage("Another model or backup operation is already in progress.")
            return
        }
        // Run on process-scoped appScope so exiting MainActivity mid-copy never leaves multi-GB orphans
        app.appScope.launch {
            coordinator.updateModelImportState {
                ModelImportState(
                    activeSlot = slot,
                    isImporting = true,
                    statusText = "Copying ${slot.label} into app storage…",
                )
            }
            var stagedFile: File? = null
            try {
                val stagedResult = container.modelStorageManager.copyModelUriToStaging(uri, slot) { copied, total ->
                    coordinator.updateModelImportState {
                        it.copy(copiedBytes = copied, totalBytes = total)
                    }
                }
                val (copiedFile, displayName) = stagedResult.getOrElse { err ->
                    coordinator.showMessage(err.message ?: "Failed to copy model file")
                    return@launch
                }
                stagedFile = copiedFile

                coordinator.updateModelImportState {
                    it.copy(statusText = "Validating ${slot.label} in isolated :ai worker…")
                }
                val inspected = try {
                    container.aiWorkerClient.inspectModelInWorker(copiedFile.absolutePath, displayName)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    coordinator.showMessage("Validation failed: ${err.message ?: err.javaClass.simpleName}")
                    return@launch
                }
                if (inspected == null) {
                    coordinator.showMessage("Could not read ${slot.fileExtension} model metadata.")
                    return@launch
                }

                val finalized = container.modelStorageManager.finalizeStagedModel(
                    stagedFile = copiedFile,
                    finalDisplayName = displayName,
                    slot = slot,
                    inspected = inspected,
                )
                stagedFile = null // Consumed or deleted by finalizeStagedModel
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
            } finally {
                stagedFile?.delete()
                coordinator.updateModelImportState { ModelImportState() }
                coordinator.releaseMaintenanceLock()
            }
        }
    }

    fun selectScannedModel(file: File, slot: ModelSlot) {
        if (indexingState.value.isRunning || searchState.value.isSearching) {
            coordinator.showMessage("Stop indexing or wait for search before changing models.")
            return
        }
        if (!coordinator.tryAcquireMaintenanceLock()) {
            coordinator.showMessage("Another model or backup operation is already in progress.")
            return
        }
        app.appScope.launch {
            coordinator.updateModelImportState {
                ModelImportState(
                    activeSlot = slot,
                    isImporting = true,
                    statusText = "Validating ${slot.label} in isolated :ai worker…",
                )
            }
            try {
                val displayName = file.name.substringAfter("${slot.prefix}__", file.name)
                val inspected = try {
                    container.aiWorkerClient.inspectModelInWorker(file.absolutePath, displayName)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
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
            } finally {
                coordinator.updateModelImportState { ModelImportState() }
                coordinator.releaseMaintenanceLock()
            }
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
            ModelSlot.PARAKEET_ASR -> current.parakeetModelSignature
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

            ModelSlot.PARAKEET_ASR -> {
                lastLazyInspectAttemptParakeetKey = "${info.file.absolutePath}|${info.signature}"
                _parakeetModelInfo.value = info
                container.settingsRepository.setParakeetModel(
                    path = info.file.absolutePath,
                    name = info.displayName,
                    signature = info.signature,
                    infoJson = encodedInfo,
                )
                val recommendedBackend = if (ModelStorageManager.prefersNpuBackend(info.displayName, info.textBackends)) {
                    AcceleratorBackend.NPU
                } else {
                    AcceleratorBackend.CPU
                }
                if (previousSig != info.signature || recommendedBackend == AcceleratorBackend.NPU) {
                    container.settingsRepository.setParakeetBackend(recommendedBackend)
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
        if (!coordinator.tryAcquireMaintenanceLock()) {
            coordinator.showMessage("Wait for the active backup or model operation to finish first.")
            return
        }
        app.appScope.launch {
            try {
                container.aiWorkerClient.shutdownWorkerAndWait()
                when (slot) {
                    ModelSlot.GEMMA_LLM -> container.settingsRepository.setGemmaModel(null, null, null)
                    ModelSlot.EMBEDDING -> container.settingsRepository.setEmbeddingModel(null, null, null)
                    ModelSlot.PARAKEET_ASR -> container.settingsRepository.setParakeetModel(null, null, null)
                }
                container.timelineRepository.purgeAllAiIndex()
                coordinator.resetSearchForModelChange()
                coordinator.showMessage("${slot.label} cleared and AI index purged.")
            } finally {
                coordinator.releaseMaintenanceLock()
            }
        }
    }

    fun purgeAiIndexManually() {
        if (indexingState.value.isRunning || searchState.value.isSearching) {
            coordinator.showMessage("Stop active AI work first.")
            return
        }
        if (!coordinator.tryAcquireMaintenanceLock()) {
            coordinator.showMessage("Wait for the active backup or model operation to finish first.")
            return
        }
        app.appScope.launch {
            try {
                container.aiWorkerClient.shutdownWorkerAndWait()
                container.timelineRepository.purgeAllAiIndex()
                coordinator.resetSearchForModelChange()
                coordinator.showMessage("AI index, embeddings, and suggestions purged.")
            } finally {
                coordinator.releaseMaintenanceLock()
            }
        }
    }

    fun setGemmaBackend(backend: AcceleratorBackend) {
        if (indexingState.value.isRunning || searchState.value.isSearching || coordinator.isMaintenanceRunning) {
            coordinator.showMessage("Stop active AI work before changing accelerator backend.")
            return
        }
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerNow()
            container.settingsRepository.setGemmaBackend(backend)
        }
    }

    fun setEmbeddingBackend(backend: AcceleratorBackend) {
        if (indexingState.value.isRunning || searchState.value.isSearching || coordinator.isMaintenanceRunning) {
            coordinator.showMessage("Stop active AI work before changing accelerator backend.")
            return
        }
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerNow()
            container.settingsRepository.setEmbeddingBackend(backend)
        }
    }

    fun setParakeetBackend(backend: AcceleratorBackend) {
        if (indexingState.value.isRunning || searchState.value.isSearching || coordinator.isMaintenanceRunning) {
            coordinator.showMessage("Stop active AI work before changing accelerator backend.")
            return
        }
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerNow()
            container.settingsRepository.setParakeetBackend(backend)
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

    fun setPreferExternalMicrophone(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setPreferExternalMicrophone(enabled) }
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
        if (testMicHeld) {
            testMicHeld = false
            testMicGeneration += 1
            container.audioRecorder.stopAndSaveAsync()
        }
        if (!container.aiWorkerClient.indexingState.value.isRunning &&
            !searchState.value.isSearching &&
            !coordinator.isMaintenanceRunning
        ) {
            container.aiWorkerClient.shutdownWorkerNow()
        }
        super.onCleared()
    }
}
