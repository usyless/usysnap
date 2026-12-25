package uk.usyless.usysnap.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.result.IntentSenderRequest
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.ai.ChatTurnContextWire
import uk.usyless.usysnap.ai.IndexingState
import uk.usyless.usysnap.ai.InspectedModelInfo
import uk.usyless.usysnap.ai.ModelRuntimeStatus
import uk.usyless.usysnap.ai.ModelSlot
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
import uk.usyless.usysnap.data.ChatTurn
import uk.usyless.usysnap.data.SampleRateOption
import uk.usyless.usysnap.data.SavedChat
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
import uk.usyless.usysnap.data.TimelineSuggestion
import uk.usyless.usysnap.snapkey.ListenerStatus
import uk.usyless.usysnap.snapkey.SnapKeyListenerService
import uk.usyless.usysnap.snapkey.SnapScreenshotService
import uk.usyless.usysnap.system.SetupChecker
import uk.usyless.usysnap.system.SetupStatus
import java.io.File
import java.util.UUID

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

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as UsySnapApp
    private val container = app.container

    val settings: StateFlow<AppSettings> = container.settingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val listenerStatus: StateFlow<ListenerStatus> = SnapKeyListenerService.statusFlow
    val recordingState: StateFlow<LiveRecordingState> = container.audioRecorder.state
    val timelineItems: StateFlow<List<TimelineItem>> = container.timelineRepository.items
    val suggestions: StateFlow<List<TimelineSuggestion>> = container.timelineRepository.suggestions
    val savedChats: StateFlow<List<SavedChat>> = container.timelineRepository.savedChats
    val playbackState: StateFlow<PlaybackState> = container.audioPlayer.state
    val indexingState: StateFlow<IndexingState> = container.aiWorkerClient.indexingState
    val modelRuntimeStatus: StateFlow<ModelRuntimeStatus> = container.aiWorkerClient.runtimeStatus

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

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _activeChat = MutableStateFlow<ActiveChatSession?>(null)
    val activeChat: StateFlow<ActiveChatSession?> = _activeChat.asStateFlow()

    private val _modelImportState = MutableStateFlow(ModelImportState())
    val modelImportState: StateFlow<ModelImportState> = _modelImportState.asStateFlow()

    private val _gemmaModelInfo = MutableStateFlow<InspectedModelInfo?>(null)
    val gemmaModelInfo: StateFlow<InspectedModelInfo?> = _gemmaModelInfo.asStateFlow()

    private val _embeddingModelInfo = MutableStateFlow<InspectedModelInfo?>(null)
    val embeddingModelInfo: StateFlow<InspectedModelInfo?> = _embeddingModelInfo.asStateFlow()

    private val _availableModelFiles = MutableStateFlow<List<File>>(emptyList())
    val availableModelFiles: StateFlow<List<File>> = _availableModelFiles.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 6)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var activeSearchJob: Job? = null
    private var textFilterJob: Job? = null
    private var pendingTrashItemIds: List<String> = emptyList()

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

    fun thumbFileFor(item: TimelineItem): File? = container.timelineRepository.thumbFileFor(item)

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
            _messages.tryEmit("Grant READ_LOGS via ADB first.")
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
            _messages.tryEmit("Grant READ_LOGS via ADB first.")
            return
        }
        viewModelScope.launch {
            SnapKeyListenerService.stop(app)
            delay(350L)
            container.settingsRepository.setListenerDesired(true)
            SnapKeyListenerService.start(app)
            _messages.tryEmit("Listener restarted")
        }
    }

    fun testScreenshot() {
        val now = System.currentTimeMillis()
        val ok = SnapScreenshotService.takeNativeScreenshot()
        if (!ok) {
            _messages.tryEmit("Enable UsySnap Screenshot Trigger in Accessibility settings first.")
            return
        }
        viewModelScope.launch {
            val captured = container.screenshotCaptureTracker.captureTriggeredScreenshot(now)
            if (captured != null) {
                _messages.tryEmit("Screenshot added to Timeline")
            }
        }
    }

    fun startTestRecording() {
        viewModelScope.launch {
            container.audioPlayer.stop()
            val ok = container.audioRecorder.start(settings.value)
            if (!ok) {
                _messages.tryEmit(container.audioRecorder.state.value.lastError ?: "Could not start recording.")
            }
        }
    }

    fun stopTestRecording() {
        viewModelScope.launch {
            val saved = container.audioRecorder.stopAndSave()
            if (saved != null) {
                val secs = "%.1fs".format(saved.durationMs / 1000.0)
                _messages.tryEmit("Saved voice note ($secs)")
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

    fun togglePlay(item: TimelineItem) {
        if (!item.isVoiceNote) return
        val file = container.timelineRepository.audioFileFor(item) ?: return
        viewModelScope.launch {
            container.audioPlayer.togglePlay(item.id, file)
        }
    }

    fun seekPlay(item: TimelineItem, fraction: Float) {
        if (!item.isVoiceNote) return
        val file = container.timelineRepository.audioFileFor(item) ?: return
        viewModelScope.launch {
            container.audioPlayer.seekTo(item.id, file, fraction)
        }
    }

    fun renameItem(item: TimelineItem, newTitle: String) {
        viewModelScope.launch {
            container.timelineRepository.renameItem(item.id, newTitle)
        }
    }

    fun removeItemFromTimeline(item: TimelineItem) {
        viewModelScope.launch {
            if (playbackState.value.noteId == item.id) {
                container.audioPlayer.stop()
            }
            ThumbnailLoader.evict(item.id)
            container.timelineRepository.removeFromTimeline(
                id = item.id,
                deleteInternalAudio = item.isVoiceNote,
            )
            _messages.tryEmit(
                if (item.isScreenshot) {
                    "Removed from timeline (screenshot file kept)"
                } else {
                    "Deleted voice note"
                },
            )
        }
    }

    fun removeItemsFromTimeline(items: List<TimelineItem>) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            val ids = items.map { it.id }.toSet()
            if (playbackState.value.noteId in ids) {
                container.audioPlayer.stop()
            }
            for (item in items) {
                ThumbnailLoader.evict(item.id)
                container.timelineRepository.removeFromTimeline(
                    id = item.id,
                    deleteInternalAudio = item.isVoiceNote,
                )
            }
            val shots = items.count { it.isScreenshot }
            val notes = items.count { it.isVoiceNote }
            val msg = when {
                shots > 0 && notes > 0 -> "Removed $shots screenshot(s) (files kept) & deleted $notes voice note(s)"
                shots > 0 -> "Removed $shots screenshot(s) from timeline (files kept)"
                else -> "Deleted $notes voice note(s)"
            }
            _messages.tryEmit(msg)
        }
    }

    /**
     * Prepares Android's system Recycling Bin confirmation [IntentSenderRequest] for one or more screenshots.
     * Any selected voice notes are deleted immediately; missing screenshot files are cleaned from timeline.
     */
    fun prepareTrashScreenshotsRequest(items: List<TimelineItem>): IntentSenderRequest? {
        val voiceNotes = items.filter { it.isVoiceNote }
        if (voiceNotes.isNotEmpty()) {
            removeItemsFromTimeline(voiceNotes)
        }
        val screenshots = items.filter { it.isScreenshot }
        if (screenshots.isEmpty()) return null

        val validPairs = screenshots.mapNotNull { shot ->
            val uriStr = shot.mediaUri ?: return@mapNotNull null
            shot to Uri.parse(uriStr)
        }
        if (validPairs.isEmpty()) {
            removeItemsFromTimeline(screenshots)
            return null
        }

        return runCatching {
            val pendingIntent = MediaStore.createTrashRequest(
                app.contentResolver,
                validPairs.map { it.second },
                true,
            )
            pendingTrashItemIds = validPairs.map { it.first.id }
            IntentSenderRequest.Builder(pendingIntent.intentSender).build()
        }.getOrElse {
            removeItemsFromTimeline(screenshots)
            _messages.tryEmit("Original screenshot file(s) not found in Gallery — removed from timeline")
            null
        }
    }

    fun prepareTrashScreenshotRequest(item: TimelineItem): IntentSenderRequest? =
        prepareTrashScreenshotsRequest(listOf(item))

    fun onTrashRequestResult(approved: Boolean) {
        val targets = pendingTrashItemIds
        pendingTrashItemIds = emptyList()
        if (targets.isEmpty()) return
        if (approved) {
            viewModelScope.launch {
                for (id in targets) {
                    ThumbnailLoader.evict(id)
                    container.timelineRepository.removeFromTimeline(id, deleteInternalAudio = false)
                }
                _messages.tryEmit(
                    if (targets.size == 1) {
                        "Moved screenshot to Recycling Bin"
                    } else {
                        "Moved ${targets.size} screenshots to Recycling Bin"
                    },
                )
            }
        } else {
            _messages.tryEmit("Move to Recycling Bin cancelled")
        }
    }

    fun buildShareIntent(item: TimelineItem): Intent? {
        val uri = container.timelineRepository.shareUriFor(item) ?: return null
        val mime = when (item.type) {
            TimelineItemType.VOICE_NOTE -> item.audioMeta?.encoding?.mimeType ?: "audio/*"
            TimelineItemType.SCREENSHOT -> "image/*"
        }
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, item.title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun buildMultiShareIntent(items: List<TimelineItem>): Intent? {
        if (items.isEmpty()) return null
        if (items.size == 1) return buildShareIntent(items.first())
        val uris = ArrayList<Uri>()
        items.forEach { item ->
            container.timelineRepository.shareUriFor(item)?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return null
        val allAudio = items.all { it.isVoiceNote }
        val allImages = items.all { it.isScreenshot }
        val mime = when {
            allAudio -> "audio/*"
            allImages -> "image/*"
            else -> "*/*"
        }
        return Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mime
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun dismissSuggestion(suggestionId: String) {
        viewModelScope.launch {
            container.timelineRepository.dismissSuggestion(suggestionId)
        }
    }

    // --- Manual Indexing (Zero background work) ---

    fun toggleIndexing(forceSuggestionsRefresh: Boolean = false) {
        if (indexingState.value.isRunning) {
            if (!indexingState.value.isCancelling) {
                container.aiWorkerClient.stopIndexing()
            }
            return
        }
        if (_searchState.value.isSearching) {
            _messages.tryEmit("Wait for the current search query to finish before indexing.")
            return
        }
        val current = settings.value
        val hasGemma = current.gemmaModelPath?.let { File(it).exists() } == true
        val hasEmbed = current.embeddingModelPath?.let { File(it).exists() } == true
        if (!hasGemma && !hasEmbed) {
            _messages.tryEmit("Select Gemma 4 E4B & EmbeddingGemma 2 models in Settings first.")
            return
        }
        if (forceSuggestionsRefresh && !hasGemma) {
            _messages.tryEmit("Add Gemma 4 E4B in Settings to refresh Mind Space insights.")
            return
        }
        container.aiWorkerClient.startIndexing(current, forceSuggestionsRefresh = forceSuggestionsRefresh)
    }

    // --- Time-Aware Smart Search, Instant Text Filter & Multi-Turn Mind Space Chat ---

    fun updateSearchQuery(newQuery: String) {
        val current = _searchState.value
        _searchState.value = current.copy(query = newQuery)
        if (current.modePreference == SearchModePreference.TEXT_ONLY) {
            runInstantTextFilter(newQuery)
        } else if (newQuery.isBlank() && !current.isSearching) {
            _searchState.value = _searchState.value.copy(
                result = null,
                progressMessage = "",
                textFilterMatchIds = null,
            )
        }
    }

    fun setSearchModePreference(pref: SearchModePreference) {
        if (_searchState.value.isSearching) return
        if (indexingState.value.isRunning && pref != SearchModePreference.TEXT_ONLY) {
            _messages.tryEmit("AI search & chat are paused while indexing runs.")
            return
        }
        val query = _searchState.value.query
        if (pref == SearchModePreference.TEXT_ONLY) {
            _activeChat.value = null
            _searchState.value = _searchState.value.copy(
                modePreference = pref,
                result = null,
                progressMessage = "",
            )
            runInstantTextFilter(query)
        } else {
            textFilterJob?.cancel()
            _searchState.value = _searchState.value.copy(
                modePreference = pref,
                textFilterMatchIds = null,
            )
        }
    }

    private fun runInstantTextFilter(rawQuery: String) {
        textFilterJob?.cancel()
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            _searchState.value = _searchState.value.copy(textFilterMatchIds = null)
            return
        }
        textFilterJob = viewModelScope.launch {
            delay(75L)
            val matchedIds = withContext(Dispatchers.IO) {
                val ftsIds = container.timelineRepository.searchFts(trimmed, limit = 500).keys
                val queryLower = trimmed.lowercase()
                val terms = queryLower.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val out = HashSet<String>(ftsIds)
                for (item in timelineItems.value) {
                    if (item.id in out) continue
                    val haystack = buildString {
                        append(item.title).append(' ')
                        append(item.summary.orEmpty()).append(' ')
                        append(item.contentText.orEmpty()).append(' ')
                        append(item.tags.joinToString(" ")).append(' ')
                        append(item.signals.actionItems.joinToString(" ")).append(' ')
                        append(item.signals.datesOrTimes.joinToString(" ")).append(' ')
                        append(item.signals.locations.joinToString(" ")).append(' ')
                        append(item.signals.ideas.joinToString(" "))
                    }.lowercase()
                    if (haystack.contains(queryLower) || terms.all { haystack.contains(it) }) {
                        out.add(item.id)
                    }
                }
                out
            }
            if (_searchState.value.modePreference == SearchModePreference.TEXT_ONLY &&
                _searchState.value.query.trim() == trimmed
            ) {
                _searchState.value = _searchState.value.copy(textFilterMatchIds = matchedIds)
            }
        }
    }

    fun submitSearch(
        explicitQuery: String? = null,
        explicitMode: SearchModePreference? = null,
        continueActiveChat: Boolean = false,
    ) {
        val currentState = _searchState.value
        val query = (explicitQuery ?: currentState.query).trim()
        val mode = explicitMode ?: currentState.modePreference

        if (mode == SearchModePreference.TEXT_ONLY) {
            _searchState.value = currentState.copy(query = query, modePreference = mode)
            runInstantTextFilter(query)
            return
        }

        if (query.isEmpty()) {
            if (!continueActiveChat) clearSearch()
            return
        }
        if (indexingState.value.isRunning) {
            _messages.tryEmit("AI search & chat are paused while indexing runs. Switch to Text for instant search.")
            return
        }
        if (currentState.isSearching) {
            _messages.tryEmit("A query is already running. Cancel it or wait for it to finish.")
            return
        }

        val existingSession = if (continueActiveChat) _activeChat.value else null
        if (existingSession?.isContextFull == true) {
            _messages.tryEmit("This chat reached the context limit. Start a new chat to continue.")
            return
        }
        val sessionId = existingSession?.id ?: UUID.randomUUID().toString()
        val priorTurns = existingSession?.turns?.map { turn ->
            ChatTurnContextWire(
                userQuery = turn.userQuery,
                answer = turn.answer,
                citedItemIds = turn.citedItemIds,
            )
        }.orEmpty()

        _searchState.value = currentState.copy(
            query = if (continueActiveChat) "" else query,
            modePreference = mode,
            isSearching = true,
            isCancelling = false,
            progressMessage = if (continueActiveChat) "Preparing follow-up…" else "Preparing query…",
            pendingUserQuery = if (continueActiveChat) query else null,
            textFilterMatchIds = null,
        )

        activeSearchJob = viewModelScope.launch {
            try {
                val result = container.aiWorkerClient.search(
                    query = query,
                    settings = settings.value,
                    modePreference = mode,
                    chatSessionId = sessionId,
                    priorTurns = priorTurns,
                    onProgress = { msg ->
                        if (!_searchState.value.isCancelling) {
                            _searchState.value = _searchState.value.copy(progressMessage = msg)
                        }
                    },
                )

                val structured = result.structuredAnswer
                if (result.contextLimitReached && structured == null && existingSession != null) {
                    _activeChat.value = existingSession.copy(
                        contextTokensUsed = result.contextTokensUsed.coerceAtLeast(existingSession.contextTokensUsed),
                        contextMaxTokens = result.contextMaxTokens,
                        isContextFull = true,
                    )
                    _searchState.value = _searchState.value.copy(
                        isSearching = false,
                        isCancelling = false,
                        progressMessage = "",
                        pendingUserQuery = null,
                        result = result,
                    )
                    _messages.tryEmit(
                        result.statusNote
                            ?: "This chat reached the context limit. Start a new chat to continue.",
                    )
                } else if (structured != null) {
                    val now = System.currentTimeMillis()
                    val newTurn = ChatTurn(
                        id = UUID.randomUUID().toString(),
                        userQuery = query,
                        timestampMs = now,
                        answer = structured.answer,
                        keyPoints = structured.keyPoints,
                        datesOrTimes = structured.datesOrTimes,
                        locations = structured.locations,
                        citedItemIds = structured.citedItems.map { it.id },
                        temporalLabel = result.temporalLabel,
                        usedSemanticSearch = result.usedSemanticSearch,
                        statusNote = result.statusNote,
                    )
                    val updatedSession = if (existingSession != null) {
                        existingSession.copy(
                            turns = existingSession.turns + newTurn,
                            contextTokensUsed = result.contextTokensUsed,
                            contextMaxTokens = result.contextMaxTokens,
                            isContextFull = result.contextLimitReached,
                        )
                    } else {
                        ActiveChatSession(
                            id = sessionId,
                            title = query.take(64),
                            turns = listOf(newTurn),
                            isSaved = false,
                            createdAtEpochMs = now,
                            contextTokensUsed = result.contextTokensUsed,
                            contextMaxTokens = result.contextMaxTokens,
                            isContextFull = result.contextLimitReached,
                        )
                    }
                    _activeChat.value = updatedSession
                    if (updatedSession.isSaved) {
                        container.timelineRepository.saveChat(
                            SavedChat(
                                id = updatedSession.id,
                                title = updatedSession.title,
                                createdAtEpochMs = updatedSession.createdAtEpochMs,
                                updatedAtEpochMs = now,
                                turns = updatedSession.turns,
                            ),
                        )
                    }
                    _searchState.value = _searchState.value.copy(
                        query = "",
                        isSearching = false,
                        isCancelling = false,
                        progressMessage = "",
                        pendingUserQuery = null,
                        result = result,
                    )
                } else {
                    if (!continueActiveChat) {
                        _activeChat.value = null
                    }
                    _searchState.value = _searchState.value.copy(
                        isSearching = false,
                        isCancelling = false,
                        progressMessage = "",
                        pendingUserQuery = null,
                        result = result,
                    )
                }
            } catch (_: CancellationException) {
                _searchState.value = _searchState.value.copy(
                    isSearching = false,
                    isCancelling = false,
                    progressMessage = "",
                    pendingUserQuery = null,
                )
                _messages.tryEmit("Query cancelled. Models unloaded.")
            } catch (t: Throwable) {
                val wasCancelling = _searchState.value.isCancelling
                _searchState.value = _searchState.value.copy(
                    isSearching = false,
                    isCancelling = false,
                    progressMessage = "",
                    pendingUserQuery = null,
                )
                if (wasCancelling) {
                    _messages.tryEmit("Query cancelled. Models unloaded.")
                } else {
                    _messages.tryEmit("Search failed: ${t.message ?: t.javaClass.simpleName}")
                }
            } finally {
                activeSearchJob = null
            }
        }
    }

    fun cancelSearch() {
        val current = _searchState.value
        if (!current.isSearching || current.isCancelling) return
        _searchState.value = current.copy(
            isCancelling = true,
            progressMessage = "Stopping active model & freeing memory…",
        )
        container.aiWorkerClient.cancelActiveSearch()
    }

    fun clearSearch() {
        if (_searchState.value.isSearching) return
        textFilterJob?.cancel()
        _activeChat.value = null
        _searchState.value = SearchUiState(modePreference = _searchState.value.modePreference)
    }

    fun toggleSaveActiveChat() {
        val session = _activeChat.value ?: return
        if (session.turns.isEmpty()) return
        viewModelScope.launch {
            if (session.isSaved) {
                container.timelineRepository.deleteSavedChat(session.id)
                _activeChat.value = session.copy(isSaved = false)
                _messages.tryEmit("Removed chat from history")
            } else {
                val now = System.currentTimeMillis()
                container.timelineRepository.saveChat(
                    SavedChat(
                        id = session.id,
                        title = session.title,
                        createdAtEpochMs = session.createdAtEpochMs,
                        updatedAtEpochMs = now,
                        turns = session.turns,
                    ),
                )
                _activeChat.value = session.copy(isSaved = true)
                _messages.tryEmit("Chat saved to history")
            }
        }
    }

    fun openSavedChat(chat: SavedChat) {
        if (_searchState.value.isSearching) return
        textFilterJob?.cancel()
        _activeChat.value = ActiveChatSession(
            id = chat.id,
            title = chat.title,
            turns = chat.turns,
            isSaved = true,
            createdAtEpochMs = chat.createdAtEpochMs,
        )
        _searchState.value = _searchState.value.copy(
            query = "",
            modePreference = SearchModePreference.ASK_LLM,
            result = null,
            textFilterMatchIds = null,
        )
    }

    fun deleteSavedChat(chatId: String) {
        viewModelScope.launch {
            container.timelineRepository.deleteSavedChat(chatId)
            val current = _activeChat.value
            if (current != null && current.id == chatId) {
                _activeChat.value = current.copy(isSaved = false)
            }
            _messages.tryEmit("Saved chat deleted")
        }
    }

    fun unloadWarmModels() {
        if (indexingState.value.isRunning || _searchState.value.isSearching) return
        container.aiWorkerClient.shutdownWorkerNow()
        _messages.tryEmit("Unloaded AI model from memory")
    }

    fun onAppBackgrounded() {
        container.aiWorkerClient.notifyAppBackgrounded()
    }

    // --- Model Selection & Purge-on-Change ---

    fun importModelFromUri(uri: Uri, slot: ModelSlot) {
        if (_modelImportState.value.isImporting) {
            _messages.tryEmit("Another model import is already in progress.")
            return
        }
        if (indexingState.value.isRunning || _searchState.value.isSearching) {
            _messages.tryEmit("Stop indexing or wait for search before changing models.")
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
                _messages.tryEmit(err.message ?: "Failed to copy model file")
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
                _messages.tryEmit("Validation failed: ${err.message ?: err.javaClass.simpleName}")
                return@launch
            }
            if (inspected == null) {
                stagedFile.delete()
                _modelImportState.value = ModelImportState()
                _messages.tryEmit("Could not read .litertlm model metadata.")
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
                _messages.tryEmit(err.message ?: "Failed to import model")
            }
        }
    }

    fun selectScannedModel(file: File, slot: ModelSlot) {
        if (indexingState.value.isRunning || _searchState.value.isSearching) {
            _messages.tryEmit("Stop indexing or wait for search before changing models.")
            return
        }
        viewModelScope.launch {
            val displayName = file.name.substringAfter("${slot.prefix}__", file.name)
            val inspected = runCatching {
                container.aiWorkerClient.inspectModelInWorker(file.absolutePath, displayName)
            }.getOrElse { err ->
                _messages.tryEmit("Validation failed: ${err.message ?: err.javaClass.simpleName}")
                return@launch
            }
            if (inspected == null) {
                _messages.tryEmit("Could not inspect model file.")
                return@launch
            }
            container.modelStorageManager.validateForSlot(slot, inspected)?.let { validationError ->
                _messages.tryEmit(validationError)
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

        container.aiWorkerClient.shutdownWorkerNow()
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
            }
        }

        // Purge entire index whenever a model changes so everything is recreated cleanly
        if (previousSig != info.signature) {
            container.timelineRepository.purgeAllAiIndex()
            _searchState.value = SearchUiState(modePreference = _searchState.value.modePreference)
            _messages.tryEmit("${slot.label} updated — AI index purged and ready to recreate.$extraSuffix")
        } else {
            _messages.tryEmit("${slot.label} ready (${info.displayName}).$extraSuffix")
        }
        scanModelsDirectory()
    }

    fun clearModel(slot: ModelSlot) {
        if (indexingState.value.isRunning || _searchState.value.isSearching) {
            _messages.tryEmit("Stop active AI work first.")
            return
        }
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerNow()
            when (slot) {
                ModelSlot.GEMMA_LLM -> container.settingsRepository.setGemmaModel(null, null, null)
                ModelSlot.EMBEDDING -> container.settingsRepository.setEmbeddingModel(null, null, null)
            }
            container.timelineRepository.purgeAllAiIndex()
            _searchState.value = SearchUiState(modePreference = _searchState.value.modePreference)
            _messages.tryEmit("${slot.label} cleared and AI index purged.")
        }
    }

    fun purgeAiIndexManually() {
        if (indexingState.value.isRunning || _searchState.value.isSearching) {
            _messages.tryEmit("Stop active AI work first.")
            return
        }
        viewModelScope.launch {
            container.aiWorkerClient.shutdownWorkerNow()
            container.timelineRepository.purgeAllAiIndex()
            _searchState.value = SearchUiState(modePreference = _searchState.value.modePreference)
            _messages.tryEmit("AI index, embeddings, and suggestions purged.")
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

    fun previewRecordingPopup(offsetDp: Int = settings.value.popupVerticalOffsetDp) {
        val ok = SnapScreenshotService.showOverlayPreview(offsetDp)
        if (!ok) {
            _messages.tryEmit("Enable UsySnap Accessibility Service first to preview the edge popup.")
        }
    }

    fun setNativeKeyOffConfirmed(confirmed: Boolean) {
        viewModelScope.launch { container.settingsRepository.setNativeKeyOffConfirmed(confirmed) }
    }

    fun setBatteryStepSkipped(skipped: Boolean) {
        viewModelScope.launch { container.settingsRepository.setBatteryStepSkipped(skipped) }
    }

    fun showMessage(text: String) {
        _messages.tryEmit(text)
    }

    override fun onCleared() {
        viewModelScope.launch {
            container.audioPlayer.stop()
            container.aiWorkerClient.shutdownWorkerNow()
        }
        super.onCleared()
    }
}
