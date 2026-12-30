package uk.usyless.usysnap.ui

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.result.IntentSenderRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.usyless.usysnap.ai.AiWorkerClient
import uk.usyless.usysnap.ai.ChatTurnContextWire
import uk.usyless.usysnap.ai.IndexingState
import uk.usyless.usysnap.ai.ModelRuntimeStatus
import uk.usyless.usysnap.ai.ResolvedSearchMode
import uk.usyless.usysnap.ai.SearchModePreference
import uk.usyless.usysnap.audio.PlaybackState
import uk.usyless.usysnap.audio.WavAudioPlayer
import uk.usyless.usysnap.data.ActiveChatSession
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.ChatTurn
import uk.usyless.usysnap.data.SavedChat
import uk.usyless.usysnap.data.SettingsRepository
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
import uk.usyless.usysnap.data.TimelineRepository
import uk.usyless.usysnap.data.TimelineSuggestion
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-scoped coordinator for Timeline search, Mind Space Chat, Saved Chats, and item actions.
 *
 * Shared across [MainActivity], [MindChatActivity], and [SavedChatsActivity] so navigating between
 * real Android Activities (enabling native ColorOS 17 cross-activity predictive back progress)
 * keeps live search, chat, playback, and warm `:ai` model state seamlessly synchronized.
 */
class MindSpaceCoordinator(
    private val app: Application,
    settingsRepository: SettingsRepository,
    private val timelineRepository: TimelineRepository,
    private val audioPlayer: WavAudioPlayer,
    private val aiWorkerClient: AiWorkerClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val settings: StateFlow<AppSettings> = settingsRepository.settingsFlow
        .stateIn(scope, SharingStarted.Eagerly, AppSettings())

    val timelineItems: StateFlow<List<TimelineItem>> = timelineRepository.items
    val hasLoadedTimeline: StateFlow<Boolean> = timelineRepository.hasLoaded
    val suggestions: StateFlow<List<TimelineSuggestion>> = timelineRepository.suggestions
    val hiddenSuggestions: StateFlow<List<TimelineSuggestion>> = timelineRepository.hiddenSuggestions
    val savedChats: StateFlow<List<SavedChat>> = timelineRepository.savedChats
    val playbackState: StateFlow<PlaybackState> = audioPlayer.state
    val indexingState: StateFlow<IndexingState> = aiWorkerClient.indexingState
    val modelRuntimeStatus: StateFlow<ModelRuntimeStatus> = aiWorkerClient.runtimeStatus

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _activeChat = MutableStateFlow<ActiveChatSession?>(null)
    val activeChat: StateFlow<ActiveChatSession?> = _activeChat.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    // StateFlow instead of replay=0 SharedFlow so a chat finishing while MainActivity is
    // backgrounded or rotating is never silently dropped.
    private val _pendingOpenChatSessionId = MutableStateFlow<String?>(null)
    val pendingOpenChatSessionId: StateFlow<String?> = _pendingOpenChatSessionId.asStateFlow()

    // Process-scoped maintenance/transfer states so rotating or backing out of MainActivity
    // never cancels an in-flight backup restore or multi-GB model import, and AI indexing/search
    // cannot race them.
    private val _modelImportState = MutableStateFlow(ModelImportState())
    val modelImportState: StateFlow<ModelImportState> = _modelImportState.asStateFlow()

    private val _backupTransferState = MutableStateFlow(BackupTransferState())
    val backupTransferState: StateFlow<BackupTransferState> = _backupTransferState.asStateFlow()

    private val maintenanceLock = AtomicBoolean(false)

    val isMaintenanceRunning: Boolean
        get() = maintenanceLock.get() ||
            _backupTransferState.value.isRunning ||
            _modelImportState.value.isImporting

    fun tryAcquireMaintenanceLock(): Boolean = maintenanceLock.compareAndSet(false, true)

    fun releaseMaintenanceLock() {
        maintenanceLock.set(false)
    }

    fun updateModelImportState(transform: (ModelImportState) -> ModelImportState) {
        _modelImportState.value = transform(_modelImportState.value)
    }

    fun updateBackupTransferState(transform: (BackupTransferState) -> BackupTransferState) {
        _backupTransferState.value = transform(_backupTransferState.value)
    }

    fun consumePendingOpenChat(sessionId: String) {
        if (_pendingOpenChatSessionId.value == sessionId) {
            _pendingOpenChatSessionId.value = null
        }
    }

    private var activeSearchJob: Job? = null
    private var textFilterJob: Job? = null
    private var pendingTrashItemIds: List<String> = emptyList()
    private var pendingTrashNonExternalItems: List<TimelineItem> = emptyList()

    init {
        scope.launch {
            var initialized = false
            timelineItems.collect {
                if (initialized) {
                    val current = _searchState.value
                    if (current.modePreference == SearchModePreference.TEXT_ONLY &&
                        current.query.isNotBlank()
                    ) {
                        runInstantTextFilter(current.query)
                    }
                }
                initialized = true
            }
        }
    }

    fun thumbFileFor(item: TimelineItem): File? =
        timelineRepository.thumbFilePathFor(item) ?: timelineRepository.localImageFilePathFor(item)

    fun localImageFileFor(item: TimelineItem): File? = timelineRepository.localImageFilePathFor(item)

    fun showMessage(text: String) {
        _messages.tryEmit(text)
    }

    // --- Search, Text Filter & Multi-Turn Mind Space Chat ---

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
        textFilterJob = scope.launch {
            delay(75L)
            val matchedIds = withContext(Dispatchers.IO) {
                val ftsIds = timelineRepository.searchFts(trimmed, limit = 500).keys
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
        if (isMaintenanceRunning) {
            _messages.tryEmit("Wait for the active backup or model operation to finish first.")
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
        if (mode == SearchModePreference.STANDALONE_CHAT) {
            val hasGemma = settings.value.gemmaModelPath?.let { File(it).exists() } == true
            if (!hasGemma) {
                _messages.tryEmit("Add Gemma 4 E4B in Settings to use Standalone chat.")
                return
            }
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

        activeSearchJob = scope.launch {
            try {
                val result = aiWorkerClient.search(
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
                    val isNewChat = existingSession == null
                    val isStandaloneSession = existingSession?.isStandalone
                        ?: (result.mode == ResolvedSearchMode.STANDALONE_CHAT)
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
                            isStandalone = isStandaloneSession,
                            createdAtEpochMs = now,
                            contextTokensUsed = result.contextTokensUsed,
                            contextMaxTokens = result.contextMaxTokens,
                            isContextFull = result.contextLimitReached,
                        )
                    }
                    _activeChat.value = updatedSession
                    if (updatedSession.isSaved) {
                        timelineRepository.saveChat(
                            SavedChat(
                                id = updatedSession.id,
                                title = updatedSession.title,
                                createdAtEpochMs = updatedSession.createdAtEpochMs,
                                updatedAtEpochMs = now,
                                turns = updatedSession.turns,
                                isStandalone = updatedSession.isStandalone,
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
                    if (isNewChat) {
                        _pendingOpenChatSessionId.value = updatedSession.id
                    }
                } else {
                    if (!continueActiveChat) {
                        _activeChat.value = null
                    }
                    val isStandaloneError = result.mode == ResolvedSearchMode.STANDALONE_CHAT
                    val isFollowUpFailure = continueActiveChat
                    _searchState.value = _searchState.value.copy(
                        isSearching = false,
                        isCancelling = false,
                        progressMessage = "",
                        pendingUserQuery = null,
                        result = when {
                            isStandaloneError -> null
                            isFollowUpFailure -> _searchState.value.result
                            else -> result
                        },
                    )
                    if ((isStandaloneError || isFollowUpFailure) && !result.statusNote.isNullOrBlank()) {
                        _messages.tryEmit(result.statusNote)
                    }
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
        aiWorkerClient.cancelActiveSearch()
    }

    fun clearSearch() {
        if (_searchState.value.isSearching) return
        textFilterJob?.cancel()
        _activeChat.value = null
        _searchState.value = SearchUiState(modePreference = _searchState.value.modePreference)
    }

    fun clearActiveChat(expectedSessionId: String? = null) {
        if (_searchState.value.isSearching) return
        val current = _activeChat.value
        if (expectedSessionId != null && current != null && current.id != expectedSessionId) {
            return
        }
        _activeChat.value = null
        if (expectedSessionId == null || _pendingOpenChatSessionId.value == expectedSessionId) {
            _pendingOpenChatSessionId.value = null
        }
        if (_searchState.value.result?.structuredAnswer != null) {
            _searchState.value = SearchUiState(modePreference = _searchState.value.modePreference)
        }
    }

    fun resetSearchForModelChange() {
        textFilterJob?.cancel()
        _activeChat.value = null
        _pendingOpenChatSessionId.value = null
        _searchState.value = SearchUiState(modePreference = _searchState.value.modePreference)
    }

    fun toggleSaveActiveChat() {
        val session = _activeChat.value ?: return
        if (session.turns.isEmpty()) return
        scope.launch {
            if (session.isSaved) {
                timelineRepository.deleteSavedChat(session.id)
                _activeChat.value = session.copy(isSaved = false)
                _messages.tryEmit("Removed chat from history")
            } else {
                val now = System.currentTimeMillis()
                timelineRepository.saveChat(
                    SavedChat(
                        id = session.id,
                        title = session.title,
                        createdAtEpochMs = session.createdAtEpochMs,
                        updatedAtEpochMs = now,
                        turns = session.turns,
                        isStandalone = session.isStandalone,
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
            isStandalone = chat.isStandalone,
            createdAtEpochMs = chat.createdAtEpochMs,
        )
        _searchState.value = _searchState.value.copy(
            query = "",
            modePreference = if (chat.isStandalone) {
                SearchModePreference.STANDALONE_CHAT
            } else {
                SearchModePreference.ASK_LLM
            },
            result = null,
            textFilterMatchIds = null,
        )
    }

    fun deleteSavedChat(chatId: String) {
        scope.launch {
            timelineRepository.deleteSavedChat(chatId)
            val current = _activeChat.value
            if (current != null && current.id == chatId) {
                _activeChat.value = current.copy(isSaved = false)
            }
            _messages.tryEmit("Saved chat deleted")
        }
    }

    fun unloadWarmModels() {
        if (indexingState.value.isRunning || _searchState.value.isSearching) return
        aiWorkerClient.shutdownWorkerNow()
        _messages.tryEmit("Unloaded AI model from memory")
    }

    // --- Mind Space Insights & Hidden Insights Actions ---

    fun dismissSuggestion(suggestionId: String) {
        scope.launch {
            timelineRepository.dismissSuggestion(suggestionId)
            _messages.tryEmit("Insight hidden")
        }
    }

    fun restoreSuggestion(suggestionId: String) {
        scope.launch {
            timelineRepository.restoreSuggestion(suggestionId)
            _messages.tryEmit("Insight restored")
        }
    }

    fun deleteSuggestion(suggestionId: String) {
        scope.launch {
            timelineRepository.deleteSuggestion(suggestionId)
            _messages.tryEmit("Insight permanently deleted")
        }
    }

    fun clearHiddenSuggestions() {
        scope.launch {
            timelineRepository.clearHiddenSuggestions()
            _messages.tryEmit("Cleared all hidden insights")
        }
    }

    fun toggleIndexingOrInsights(forceSuggestionsRefresh: Boolean = false) {
        if (indexingState.value.isRunning) {
            if (!indexingState.value.isCancelling) {
                aiWorkerClient.stopIndexing()
            }
            return
        }
        if (isMaintenanceRunning) {
            _messages.tryEmit("Wait for the active backup or model operation to finish first.")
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
        aiWorkerClient.startIndexing(current, forceSuggestionsRefresh = forceSuggestionsRefresh)
    }

    // --- Shared Timeline Item Actions (usable from Timeline & Mind Space Chat) ---

    fun togglePlay(item: TimelineItem) {
        if (!item.isVoiceNote) return
        val file = timelineRepository.audioFileFor(item) ?: return
        scope.launch {
            audioPlayer.togglePlay(item.id, file)
        }
    }

    fun seekPlay(item: TimelineItem, fraction: Float) {
        if (!item.isVoiceNote) return
        val file = timelineRepository.audioFileFor(item) ?: return
        scope.launch {
            audioPlayer.seekTo(item.id, file, fraction)
        }
    }

    fun renameItem(item: TimelineItem, newTitle: String) {
        scope.launch {
            timelineRepository.renameItem(item.id, newTitle)
        }
    }

    fun removeItemFromTimeline(item: TimelineItem) {
        scope.launch {
            if (playbackState.value.noteId == item.id) {
                audioPlayer.stop()
            }
            ThumbnailLoader.evict(item.id)
            timelineRepository.removeFromTimeline(
                id = item.id,
                deleteInternalAudio = item.isVoiceNote,
            )
            _messages.tryEmit(
                when (item.type) {
                    TimelineItemType.SCREENSHOT ->
                        if (item.hasExternalMediaUri) {
                            "Removed from timeline (screenshot file kept)"
                        } else {
                            "Deleted screenshot"
                        }
                    TimelineItemType.PHOTO -> "Removed photo from timeline (original gallery file kept)"
                    TimelineItemType.TEXT_NOTE -> "Deleted note"
                    TimelineItemType.VOICE_NOTE -> "Deleted voice note"
                },
            )
        }
    }

    fun removeItemsFromTimeline(items: List<TimelineItem>) {
        if (items.isEmpty()) return
        scope.launch {
            val ids = items.map { it.id }.toSet()
            if (playbackState.value.noteId in ids) {
                audioPlayer.stop()
            }
            for (item in items) {
                ThumbnailLoader.evict(item.id)
                timelineRepository.removeFromTimeline(
                    id = item.id,
                    deleteInternalAudio = item.isVoiceNote,
                )
            }
            val shots = items.count { it.isScreenshot }
            val photos = items.count { it.isPhoto }
            val textNotes = items.count { it.isTextNote }
            val voiceNotes = items.count { it.isVoiceNote }
            val parts = buildList {
                if (shots > 0) add("$shots screenshot(s)")
                if (photos > 0) add("$photos photo(s)")
                if (voiceNotes > 0) add("$voiceNotes voice note(s)")
                if (textNotes > 0) add("$textNotes note(s)")
            }
            _messages.tryEmit("Removed ${parts.joinToString(", ")}")
        }
    }

    fun prepareTrashScreenshotsRequest(items: List<TimelineItem>): IntentSenderRequest? {
        val nonExternal = items.filter { !it.hasExternalMediaUri }
        val externalShots = items.filter { it.hasExternalMediaUri }
        if (externalShots.isEmpty()) {
            if (nonExternal.isNotEmpty()) {
                removeItemsFromTimeline(nonExternal)
            }
            return null
        }

        val validPairs = externalShots.mapNotNull { shot ->
            val uriStr = shot.mediaUri ?: return@mapNotNull null
            shot to Uri.parse(uriStr)
        }
        if (validPairs.isEmpty()) {
            removeItemsFromTimeline(items)
            return null
        }

        return runCatching {
            val pendingIntent = MediaStore.createTrashRequest(
                app.contentResolver,
                validPairs.map { it.second },
                true,
            )
            // Defer removing non-external items until the user confirms the system Trash dialog
            // so cancelling the dialog never destroys selected voice notes / text notes / photos.
            pendingTrashItemIds = validPairs.map { it.first.id }
            pendingTrashNonExternalItems = nonExternal
            IntentSenderRequest.Builder(pendingIntent.intentSender).build()
        }.getOrElse {
            removeItemsFromTimeline(items)
            _messages.tryEmit("Original screenshot file(s) not found in Gallery — removed from timeline")
            null
        }
    }

    fun onTrashRequestResult(approved: Boolean) {
        val targets = pendingTrashItemIds
        val extraNonExternal = pendingTrashNonExternalItems
        pendingTrashItemIds = emptyList()
        pendingTrashNonExternalItems = emptyList()
        if (targets.isEmpty() && extraNonExternal.isEmpty()) return
        if (approved) {
            scope.launch {
                val allIdsToStop = buildSet {
                    addAll(targets)
                    extraNonExternal.forEach { add(it.id) }
                }
                if (playbackState.value.noteId in allIdsToStop) {
                    audioPlayer.stop()
                }
                for (id in targets) {
                    ThumbnailLoader.evict(id)
                    timelineRepository.removeFromTimeline(id, deleteInternalAudio = false)
                }
                for (item in extraNonExternal) {
                    ThumbnailLoader.evict(item.id)
                    timelineRepository.removeFromTimeline(
                        id = item.id,
                        deleteInternalAudio = item.isVoiceNote,
                    )
                }
                _messages.tryEmit(
                    when {
                        extraNonExternal.isNotEmpty() ->
                            "Moved ${targets.size} screenshot(s) to Recycling Bin and removed ${extraNonExternal.size} other item(s)"
                        targets.size == 1 -> "Moved screenshot to Recycling Bin"
                        else -> "Moved ${targets.size} screenshots to Recycling Bin"
                    },
                )
            }
        } else {
            _messages.tryEmit("Move to Recycling Bin cancelled")
        }
    }

    private fun resolveImageMimeType(uri: Uri, item: TimelineItem): String {
        app.contentResolver.getType(uri)
            ?.takeIf { it.startsWith("image/") && it != "image/*" }
            ?.let { return it }
        val fileName = (item.localImageFileName ?: item.thumbFileName).orEmpty().lowercase()
        return when {
            fileName.endsWith(".png") -> "image/png"
            fileName.endsWith(".webp") -> "image/webp"
            fileName.endsWith(".jpg") || fileName.endsWith(".jpeg") -> "image/jpeg"
            else -> "image/*"
        }
    }

    fun buildShareIntent(item: TimelineItem): Intent? {
        if (item.isTextNote) {
            val body = item.contentText?.takeIf { it.isNotBlank() } ?: item.summary.orEmpty()
            val text = if (!item.isDefaultTitle && body.isNotBlank()) "${item.title}\n\n$body" else body.ifBlank { item.title }
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, item.title)
                putExtra(Intent.EXTRA_TITLE, item.title)
                putExtra(Intent.EXTRA_TEXT, text)
            }
        }
        val uri = timelineRepository.shareUriFor(item) ?: return null
        val mime = when (item.type) {
            TimelineItemType.VOICE_NOTE -> item.audioMeta?.encoding?.mimeType ?: "audio/*"
            TimelineItemType.SCREENSHOT, TimelineItemType.PHOTO -> resolveImageMimeType(uri, item)
            TimelineItemType.TEXT_NOTE -> "text/plain"
        }
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, item.title)
            putExtra(Intent.EXTRA_TITLE, item.title)
            clipData = ClipData.newUri(app.contentResolver, item.title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun buildMultiShareIntent(items: List<TimelineItem>): Intent? {
        if (items.isEmpty()) return null
        if (items.size == 1) return buildShareIntent(items.first())
        if (items.all { it.isTextNote }) {
            val combined = items.joinToString("\n\n---\n\n") { item ->
                val body = item.contentText.orEmpty()
                if (body.isNotBlank()) "${item.title}\n$body" else item.title
            }
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, combined)
            }
        }
        val uriItems = ArrayList<Pair<TimelineItem, Uri>>()
        items.forEach { item ->
            timelineRepository.shareUriFor(item)?.let { uriItems.add(item to it) }
        }
        if (uriItems.isEmpty()) return null
        val uris = ArrayList(uriItems.map { it.second })
        val allAudio = uriItems.all { it.first.isVoiceNote }
        val allImages = uriItems.all { it.first.isVisualMedia }
        val mime = when {
            allAudio -> "audio/*"
            allImages -> {
                val distinctMimes = uriItems.map { (item, uri) -> resolveImageMimeType(uri, item) }.distinct()
                if (distinctMimes.size == 1) distinctMimes.first() else "image/*"
            }
            else -> "*/*"
        }
        val clip = ClipData.newUri(app.contentResolver, "Shared captures", uris.first()).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        return Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mime
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
