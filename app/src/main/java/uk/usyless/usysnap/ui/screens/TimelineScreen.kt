package uk.usyless.usysnap.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.usyless.usysnap.R
import uk.usyless.usysnap.ai.IndexingPhase
import uk.usyless.usysnap.ai.IndexingState
import uk.usyless.usysnap.ai.LoadedModelKind
import uk.usyless.usysnap.ai.ModelRuntimeStatus
import uk.usyless.usysnap.ai.ResolvedSearchMode
import uk.usyless.usysnap.ai.SearchIntentRouter
import uk.usyless.usysnap.ai.SearchModePreference
import uk.usyless.usysnap.ai.StructuredMindAnswer
import uk.usyless.usysnap.audio.LiveRecordingState
import uk.usyless.usysnap.audio.PlaybackState
import uk.usyless.usysnap.data.ActiveChatSession
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.ChatTurn
import uk.usyless.usysnap.data.ProcessingStatus
import uk.usyless.usysnap.data.SavedChat
import uk.usyless.usysnap.data.SuggestionCategory
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
import uk.usyless.usysnap.data.TimelineSuggestion
import uk.usyless.usysnap.ui.SearchUiState
import uk.usyless.usysnap.ui.ThumbnailLoader
import uk.usyless.usysnap.ui.components.PredictiveBackOverlay
import uk.usyless.usysnap.ui.components.TimelineFastScrollbar
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class TimelineFilter(val label: String) {
    ALL("All"),
    VOICE("Voice"),
    SCREENSHOTS("Screenshots"),
    UNINDEXED("Unindexed"),
}

private sealed class TimelineDisplayRow {
    abstract val key: String
    abstract val scrollDateLabel: String
    abstract val contentType: String

    data class DayHeader(
        val label: String,
        override val scrollDateLabel: String,
    ) : TimelineDisplayRow() {
        override val key: String = "day_$label"
        override val contentType: String = "day_header"
    }

    data class SingleEntry(
        val item: TimelineItem,
        override val scrollDateLabel: String,
    ) : TimelineDisplayRow() {
        override val key: String = item.id
        override val contentType: String = if (item.isVoiceNote) "voice_card" else "shot_card"
    }

    data class GridPair(
        val items: List<TimelineItem>,
        override val scrollDateLabel: String,
    ) : TimelineDisplayRow() {
        override val key: String = "grid_${items.first().id}"
        override val contentType: String = "grid_pair"
    }
}

private val TIME_ONLY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val FULL_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d · HH:mm")
private val SECTION_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, MMM d")
private val SECTION_DATE_YEAR_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, MMM d, yyyy")
private val SCROLL_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d")
private val SCROLL_DATE_YEAR_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TimelineScreen(
    items: List<TimelineItem>,
    suggestions: List<TimelineSuggestion>,
    settings: AppSettings,
    playbackState: PlaybackState,
    recordingState: LiveRecordingState,
    indexingState: IndexingState,
    runtimeStatus: ModelRuntimeStatus,
    searchState: SearchUiState,
    activeChat: ActiveChatSession?,
    savedChats: List<SavedChat>,
    thumbFileFor: (TimelineItem) -> File?,
    onUpdateSearchQuery: (String) -> Unit,
    onSelectSearchMode: (SearchModePreference) -> Unit,
    onSubmitSearch: (String?, SearchModePreference?) -> Unit,
    onSubmitFollowUp: (String) -> Unit,
    onCancelSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onToggleSaveChat: () -> Unit,
    onOpenSavedChat: (SavedChat) -> Unit,
    onDeleteSavedChat: (String) -> Unit,
    onUnloadWarmModels: () -> Unit,
    onToggleIndexing: (Boolean) -> Unit,
    onDismissSuggestion: (String) -> Unit,
    onTogglePlay: (TimelineItem) -> Unit,
    onSeek: (TimelineItem, Float) -> Unit,
    onRename: (TimelineItem, String) -> Unit,
    onRemoveFromTimeline: (TimelineItem) -> Unit,
    onRemoveMultipleFromTimeline: (List<TimelineItem>) -> Unit,
    onMoveScreenshotsToTrash: (List<TimelineItem>) -> Unit,
    onBuildShareIntent: (TimelineItem) -> Intent?,
    onBuildMultiShareIntent: (List<TimelineItem>) -> Intent?,
    onOpenModelSettings: () -> Unit,
    onCopyFeedback: (String) -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val haptics = LocalHapticFeedback.current
    val listState = rememberLazyListState()

    var activeFilter by rememberSaveable { mutableStateOf(TimelineFilter.ALL) }
    var galleryGridMode by rememberSaveable { mutableStateOf(false) }
    var itemToRename by remember { mutableStateOf<TimelineItem?>(null) }
    var itemToDelete by remember { mutableStateOf<TimelineItem?>(null) }
    var selectedDetailItem by remember { mutableStateOf<TimelineItem?>(null) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    var showSavedChatsPage by rememberSaveable { mutableStateOf(false) }

    // Keep selection set pruned if items are removed
    LaunchedEffect(items) {
        if (selectedIds.isNotEmpty()) {
            val validIds = items.map { it.id }.toSet()
            val pruned = selectedIds.intersect(validIds)
            if (pruned.size != selectedIds.size) {
                selectedIds = pruned
            }
        }
    }

    val isSelectionMode = selectedIds.isNotEmpty()
    val itemsById = remember(items) { items.associateBy { it.id } }

    fun toggleSelection(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun startSelection(id: String) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        selectedIds = selectedIds + id
    }

    val modelsConfigured = remember(settings.gemmaModelPath, settings.embeddingModelPath) {
        val hasGemma = settings.gemmaModelPath?.let { File(it).exists() } == true
        val hasEmbed = settings.embeddingModelPath?.let { File(it).exists() } == true
        hasGemma to hasEmbed
    }
    val hasAnyModel = modelsConfigured.first || modelsConfigured.second
    val pendingCount = remember(items, settings.gemmaModelSignature, settings.embeddingModelSignature) {
        items.count { item ->
            val needsLlm = modelsConfigured.first &&
                (item.contentText.isNullOrBlank() || item.llmModelSignature != settings.gemmaModelSignature)
            val needsEmbed = modelsConfigured.second &&
                (item.embedModelSignature != settings.embeddingModelSignature || item.processingStatus != ProcessingStatus.COMPLETED)
            needsLlm || needsEmbed || item.processingStatus == ProcessingStatus.FAILED
        }
    }

    val searchResult = searchState.result
    val hasActiveChat = activeChat != null && activeChat.turns.isNotEmpty()
    val isTextFilterActive = searchState.modePreference == SearchModePreference.TEXT_ONLY &&
        searchState.query.isNotBlank()
    val isShowingAiSearchResults = !hasActiveChat &&
        !isTextFilterActive &&
        searchResult != null &&
        searchState.query.isNotBlank()

    // Compute filtered timeline + flat display rows OFF the main thread so 1,000+ entries stay smooth
    val filteredTimeline by produceState(
        initialValue = emptyList<TimelineItem>(),
        items,
        activeFilter,
        isTextFilterActive,
        searchState.textFilterMatchIds,
    ) {
        value = withContext(Dispatchers.Default) {
            val base = if (isTextFilterActive) {
                val allowed = searchState.textFilterMatchIds
                if (allowed != null) items.filter { it.id in allowed } else items
            } else {
                items
            }
            when (activeFilter) {
                TimelineFilter.ALL -> base
                TimelineFilter.VOICE -> base.filter { it.isVoiceNote }
                TimelineFilter.SCREENSHOTS -> base.filter { it.isScreenshot }
                TimelineFilter.UNINDEXED -> base.filter { !it.isIndexed }
            }
        }
    }

    val displayRows by produceState(
        initialValue = emptyList<TimelineDisplayRow>(),
        filteredTimeline,
        galleryGridMode,
    ) {
        value = withContext(Dispatchers.Default) {
            if (filteredTimeline.isEmpty()) return@withContext emptyList()
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            val currentYear = today.year

            val grouped = LinkedHashMap<LocalDate, MutableList<TimelineItem>>()
            for (item in filteredTimeline) {
                val date = Instant.ofEpochMilli(item.createdAtEpochMs).atZone(zone).toLocalDate()
                grouped.getOrPut(date) { ArrayList() }.add(item)
            }

            val rows = ArrayList<TimelineDisplayRow>(filteredTimeline.size + grouped.size)
            grouped.entries
                .sortedByDescending { it.key }
                .forEach { (date, dayItems) ->
                    val headerLabel = when {
                        date == today -> "Today"
                        date == today.minusDays(1) -> "Yesterday"
                        date.year == currentYear -> SECTION_DATE_FORMAT.format(date)
                        else -> SECTION_DATE_YEAR_FORMAT.format(date)
                    }
                    val scrollLabel = when {
                        date == today -> "Today"
                        date == today.minusDays(1) -> "Yesterday"
                        date.year == currentYear -> SCROLL_DATE_FORMAT.format(date)
                        else -> SCROLL_DATE_YEAR_FORMAT.format(date)
                    }
                    rows.add(TimelineDisplayRow.DayHeader(headerLabel, scrollLabel))
                    if (galleryGridMode) {
                        dayItems.chunked(2).forEach { pair ->
                            rows.add(TimelineDisplayRow.GridPair(pair, scrollLabel))
                        }
                    } else {
                        dayItems.forEach { entry ->
                            rows.add(TimelineDisplayRow.SingleEntry(entry, scrollLabel))
                        }
                    }
                }
            rows
        }
    }

    val rowDateLabels = remember(displayRows) {
        displayRows.map { it.scrollDateLabel }
    }

    // Calculate the exact LazyColumn index where timeline rows begin (for accurate date scrollbar mapping)
    val showSuggestionsStrip = !hasActiveChat && !isShowingAiSearchResults && !isTextFilterActive && suggestions.isNotEmpty()
    val timelineStartIndex = remember(
        recordingState.isRecording,
        showSuggestionsStrip,
        isTextFilterActive,
    ) {
        var idx = 3 // header, indexing_bar, search_bar
        if (recordingState.isRecording) idx += 1
        if (showSuggestionsStrip) idx += 1
        if (isTextFilterActive) idx += 1
        idx += 1 // filter_row
        idx
    }

    // Predictive back to exit multi-selection or direct AI search results on the Timeline
    PredictiveBackHandler(enabled = !showSavedChatsPage && !hasActiveChat && (isSelectionMode || isShowingAiSearchResults)) { progressFlow ->
        try {
            progressFlow.collect {}
            if (isSelectionMode) {
                selectedIds = emptySet()
            } else if (isShowingAiSearchResults && !searchState.isSearching) {
                onClearSearch()
            }
        } catch (_: CancellationException) {
            // User released the back gesture without completing it
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Keep the Timeline composed underneath full-page overlays so predictive back gestures
        // smoothly reveal the live Timeline (and preserve exact scroll position).
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Header OR Multi-Selection Contextual Bar
            item(key = "header", contentType = "header") {
                if (isSelectionMode) {
                    val visibleIds = remember(filteredTimeline, searchResult, isShowingAiSearchResults) {
                        if (isShowingAiSearchResults) {
                            searchResult.hits.map { it.item.id }.toSet()
                        } else {
                            filteredTimeline.map { it.id }.toSet()
                        }
                    }
                    val selectedItems = remember(items, selectedIds) {
                        items.filter { it.id in selectedIds }
                    }
                    val allVisibleSelected = visibleIds.isNotEmpty() && visibleIds.all { it in selectedIds }

                    Card(
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                IconButton(onClick = { selectedIds = emptySet() }) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_close),
                                        contentDescription = "Exit selection",
                                    )
                                }
                                Text(
                                    text = "${selectedItems.size} selected",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = {
                                        selectedIds = if (allVisibleSelected) {
                                            emptySet()
                                        } else {
                                            selectedIds + visibleIds
                                        }
                                    },
                                ) {
                                    Text(if (allVisibleSelected) "None" else "All")
                                }
                                IconButton(
                                    onClick = {
                                        onBuildMultiShareIntent(selectedItems)?.let { share ->
                                            try {
                                                context.startActivity(Intent.createChooser(share, "Share captures"))
                                            } catch (_: Exception) {}
                                        }
                                    },
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_share),
                                        contentDescription = "Share selected",
                                    )
                                }
                                IconButton(onClick = { showBatchDeleteDialog = true }) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_delete),
                                        contentDescription = "Remove selected",
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Mind Timeline",
                                style = MaterialTheme.typography.headlineLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "${items.count { it.isVoiceNote }} voice · ${items.count { it.isScreenshot }} screenshots",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (runtimeStatus.loadedModel != LoadedModelKind.NONE) {
                            val isIdleWarm = runtimeStatus.busyReason == null &&
                                !indexingState.isRunning &&
                                !searchState.isSearching
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .clickable(enabled = isIdleWarm) { onUnloadWarmModels() },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = when (runtimeStatus.loadedModel) {
                                            LoadedModelKind.GEMMA_LLM ->
                                                "Gemma 4 · ${runtimeStatus.activeBackend?.label ?: ""}" +
                                                    if (isIdleWarm) " (Warm)" else ""
                                            LoadedModelKind.EMBEDDING_GEMMA ->
                                                "Embed · ${runtimeStatus.activeBackend?.label ?: ""}" +
                                                    if (isIdleWarm) " (Warm)" else ""
                                            LoadedModelKind.NONE -> ""
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    if (isIdleWarm) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_close),
                                            contentDescription = "Unload warm model",
                                            modifier = Modifier.size(13.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Manual Indexing Control Bar at the top of the Timeline
            item(key = "indexing_bar", contentType = "indexing_bar") {
                ManualIndexingBar(
                    totalItems = items.size,
                    pendingCount = pendingCount,
                    hasGemma = modelsConfigured.first,
                    hasEmbed = modelsConfigured.second,
                    indexingState = indexingState,
                    isSearching = searchState.isSearching,
                    onToggleIndexing = onToggleIndexing,
                    onOpenModelSettings = onOpenModelSettings,
                )
            }

            // Smart Mind Space Search, Text Filter & Chat Entry Bar
            item(key = "search_bar", contentType = "search_bar") {
                MindSpaceSearchBar(
                    searchState = searchState,
                    indexingRunning = indexingState.isRunning,
                    hasActiveChat = hasActiveChat,
                    savedChatsCount = savedChats.size,
                    onQueryChange = onUpdateSearchQuery,
                    onSelectMode = onSelectSearchMode,
                    onSubmit = {
                        focusManager.clearFocus()
                        if (hasActiveChat && searchState.modePreference != SearchModePreference.TEXT_ONLY) {
                            onSubmitFollowUp(searchState.query)
                        } else {
                            onSubmitSearch(null, null)
                        }
                    },
                    onCancelSearch = onCancelSearch,
                    onClear = {
                        focusManager.clearFocus()
                        onClearSearch()
                    },
                    onOpenChatHistory = { showSavedChatsPage = true },
                )
            }

            // Live recording banner
            if (recordingState.isRecording) {
                item(key = "recording_banner", contentType = "recording_banner") {
                    Card(
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_mic),
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                            Column {
                                Text(
                                    text = "Recording voice note…",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = "${formatDuration(recordingState.elapsedMs)} · ${recordingState.activeSource?.label ?: ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }

            if (isShowingAiSearchResults) {
                val activeResult = searchResult
                // Direct Semantic + FTS Search Results
                if (!activeResult.statusNote.isNullOrBlank()) {
                    item(key = "search_note", contentType = "search_note") {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = activeResult.statusNote,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }

                item(key = "search_hits_header", contentType = "search_hits_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = buildString {
                                append("Matching Entries (${activeResult.hits.size})")
                                if (activeResult.usedSemanticSearch) append(" · Semantic + Time")
                                activeResult.temporalLabel?.let { append(" · $it") }
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TextButton(onClick = onClearSearch) {
                            Text("Back to Timeline")
                        }
                    }
                }

                if (activeResult.hits.isEmpty()) {
                    item(key = "no_hits", contentType = "empty") {
                        Card(
                            shape = RoundedCornerShape(24.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "No matching captures found",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "Try rephrasing, or tap Ask Gemma to check your recent entries.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                } else {
                    items(
                        activeResult.hits,
                        key = { "hit_${it.item.id}" },
                        contentType = { if (it.item.isVoiceNote) "voice_card" else "shot_card" },
                    ) { hit ->
                        val isSelected = hit.item.id in selectedIds
                        TimelineEntryCard(
                            item = hit.item,
                            playbackState = playbackState,
                            thumbFile = thumbFileFor(hit.item),
                            matchBadge = "%.0f%% match".format((hit.score * 100f).coerceIn(1f, 99f)),
                            isIndexingRunning = indexingState.isRunning,
                            isSelected = isSelected,
                            isSelectionMode = isSelectionMode,
                            onTogglePlay = { onTogglePlay(hit.item) },
                            onSeek = { onSeek(hit.item, it) },
                            onClick = {
                                if (isSelectionMode) toggleSelection(hit.item.id) else selectedDetailItem = hit.item
                            },
                            onLongClick = { startSelection(hit.item.id) },
                            onShare = {
                                onBuildShareIntent(hit.item)?.let { share ->
                                    try { context.startActivity(Intent.createChooser(share, "Share capture")) } catch (_: Exception) {}
                                }
                            },
                            onRename = { itemToRename = hit.item },
                            onDelete = { itemToDelete = hit.item },
                        )
                    }
                }
            } else {
                // Post-Index Suggestions Strip at the top of the Timeline
                if (showSuggestionsStrip) {
                    item(key = "suggestions_strip", contentType = "suggestions") {
                        SuggestionsSection(
                            suggestions = suggestions,
                            itemsById = itemsById,
                            onDismiss = onDismissSuggestion,
                            onOpenSourceItem = { selectedDetailItem = it },
                        )
                    }
                }

                // Instant text filter indicator banner
                if (isTextFilterActive) {
                    item(key = "text_filter_banner", contentType = "text_filter_banner") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Text filter: ${filteredTimeline.size} match(es) for \"${searchState.query.trim()}\"",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { onUpdateSearchQuery("") }) {
                                Text("Clear")
                            }
                        }
                    }
                }

                // Filter chips + List/Gallery toggle
                item(key = "filters", contentType = "filters") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        LazyRow(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(TimelineFilter.entries, key = { it.name }) { filter ->
                                FilterChip(
                                    selected = activeFilter == filter,
                                    onClick = { activeFilter = filter },
                                    label = { Text(filter.label) },
                                )
                            }
                        }
                        IconButton(onClick = { galleryGridMode = !galleryGridMode }) {
                            Icon(
                                painter = painterResource(
                                    if (galleryGridMode) R.drawable.ic_timeline else R.drawable.ic_grid,
                                ),
                                contentDescription = if (galleryGridMode) "Timeline list view" else "Gallery grid view",
                            )
                        }
                    }
                }

                if (displayRows.isEmpty()) {
                    item(key = "empty_timeline", contentType = "empty") {
                        Card(
                            shape = RoundedCornerShape(28.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    painter = painterResource(
                                        if (isTextFilterActive) R.drawable.ic_search else R.drawable.ic_sparkle,
                                    ),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(42.dp),
                                )
                                Text(
                                    text = when {
                                        isTextFilterActive -> "No text matches found"
                                        items.isEmpty() -> "Your Mind Timeline is empty"
                                        else -> "No entries in this filter"
                                    },
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = when {
                                        isTextFilterActive ->
                                            "No titles, transcripts, OCR text, or tags matched \"${searchState.query.trim()}\"."
                                        items.isEmpty() ->
                                            "Tap the Snap Key to capture screenshots, or press & hold / triple-press to record voice notes. Then run Index whenever you want Gemma 4 & EmbeddingGemma 2 to transcribe and index them."
                                        else -> "Switch filters above to see your other captures."
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (!hasAnyModel && items.isEmpty()) {
                                    FilledTonalButton(onClick = onOpenModelSettings) {
                                        Text("Set Up AI Models")
                                    }
                                }
                            }
                        }
                    }
                } else {
                    items(
                        items = displayRows,
                        key = { it.key },
                        contentType = { it.contentType },
                    ) { row ->
                        when (row) {
                            is TimelineDisplayRow.DayHeader -> {
                                Text(
                                    text = row.label,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }

                            is TimelineDisplayRow.GridPair -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    row.items.forEach { entry ->
                                        CompactGalleryTile(
                                            item = entry,
                                            thumbFile = thumbFileFor(entry),
                                            isPlaying = playbackState.noteId == entry.id && playbackState.isPlaying,
                                            isSelected = entry.id in selectedIds,
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                if (isSelectionMode) toggleSelection(entry.id) else selectedDetailItem = entry
                                            },
                                            onLongClick = { startSelection(entry.id) },
                                            onTogglePlay = { onTogglePlay(entry) },
                                        )
                                    }
                                    if (row.items.size == 1) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }

                            is TimelineDisplayRow.SingleEntry -> {
                                val entry = row.item
                                TimelineEntryCard(
                                    item = entry,
                                    playbackState = playbackState,
                                    thumbFile = thumbFileFor(entry),
                                    matchBadge = null,
                                    isIndexingRunning = indexingState.isRunning,
                                    isSelected = entry.id in selectedIds,
                                    isSelectionMode = isSelectionMode,
                                    onTogglePlay = { onTogglePlay(entry) },
                                    onSeek = { onSeek(entry, it) },
                                    onClick = {
                                        if (isSelectionMode) toggleSelection(entry.id) else selectedDetailItem = entry
                                    },
                                    onLongClick = { startSelection(entry.id) },
                                    onShare = {
                                        onBuildShareIntent(entry)?.let { share ->
                                            try { context.startActivity(Intent.createChooser(share, "Share capture")) } catch (_: Exception) {}
                                        }
                                    },
                                    onRename = { itemToRename = entry },
                                    onDelete = { itemToDelete = entry },
                                )
                            }
                        }
                    }
                }
            }

            item(key = "bottom_spacer", contentType = "spacer") { Spacer(modifier = Modifier.height(10.dp)) }
        }

        // Draggable Date Fast Scrollbar (active when viewing timeline list/grid or text-filtered timeline)
        if (!hasActiveChat && !showSavedChatsPage && !isShowingAiSearchResults && rowDateLabels.isNotEmpty()) {
            TimelineFastScrollbar(
                listState = listState,
                timelineStartIndex = timelineStartIndex,
                rowDateLabels = rowDateLabels,
                layoutResetKey = Triple(activeFilter, galleryGridMode, isTextFilterActive),
            )
        }

        // Keep the last non-null chat session around briefly during exit slide-out animation
        var renderedChatSession by remember { mutableStateOf<ActiveChatSession?>(null) }
        if (hasActiveChat) {
            renderedChatSession = activeChat
        }

        // Full-page Mind Space Chat overlay with expressive slide transition + predictive back
        AnimatedVisibility(
            visible = hasActiveChat,
            enter = slideInHorizontally(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                initialOffsetX = { fullWidth -> fullWidth / 3 },
            ) + fadeIn(),
            exit = slideOutHorizontally(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
                targetOffsetX = { fullWidth -> fullWidth / 2 },
            ) + fadeOut(),
        ) {
            val chatSession = renderedChatSession ?: return@AnimatedVisibility
            PredictiveBackOverlay(
                enabled = hasActiveChat && !showSavedChatsPage && !searchState.isSearching,
                onBack = onClearSearch,
            ) {
                ActiveChatFullPage(
                    session = chatSession,
                    itemsById = itemsById,
                    runtimeStatus = runtimeStatus,
                    indexingRunning = indexingState.isRunning,
                    isSearching = searchState.isSearching,
                    isCancelling = searchState.isCancelling,
                    progressMessage = searchState.progressMessage,
                    pendingUserQuery = searchState.pendingUserQuery,
                    onToggleSave = onToggleSaveChat,
                    onOpenHistory = { showSavedChatsPage = true },
                    onCloseChat = onClearSearch,
                    onUnloadWarmModels = onUnloadWarmModels,
                    onSendFollowUp = { followUp ->
                        focusManager.clearFocus()
                        onSubmitFollowUp(followUp)
                    },
                    onCancelSearch = onCancelSearch,
                    onOpenItem = { selectedDetailItem = it },
                )
            }
        }

        // Full-page searchable Saved Chats overlay with expressive slide transition + predictive back
        AnimatedVisibility(
            visible = showSavedChatsPage,
            enter = slideInHorizontally(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                initialOffsetX = { fullWidth -> fullWidth / 3 },
            ) + fadeIn(),
            exit = slideOutHorizontally(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
                targetOffsetX = { fullWidth -> fullWidth / 2 },
            ) + fadeOut(),
        ) {
            PredictiveBackOverlay(
                enabled = showSavedChatsPage,
                onBack = { showSavedChatsPage = false },
            ) {
                SavedChatsFullPage(
                    savedChats = savedChats,
                    onBack = { showSavedChatsPage = false },
                    onOpenChat = { chat ->
                        showSavedChatsPage = false
                        onOpenSavedChat(chat)
                    },
                    onDeleteChat = onDeleteSavedChat,
                )
            }
        }
    }

    // Rename dialog
    itemToRename?.let { target ->
        var text by remember(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = { itemToRename = null },
            title = { Text("Rename entry") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    label = { Text("Title") },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRename(target, text)
                        itemToRename = null
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { itemToRename = null }) { Text("Cancel") }
            },
        )
    }

    // Delete / Remove dialog (screenshots get BOTH "Remove from timeline" AND "Move to Recycling Bin")
    itemToDelete?.let { target ->
        if (target.isScreenshot) {
            AlertDialog(
                onDismissRequest = { itemToDelete = null },
                title = { Text("Remove screenshot?") },
                text = {
                    Text("You can remove \"${target.title}\" from UsySnap's timeline while keeping the original image in Gallery, or move the actual screenshot file to the system Recycling Bin.")
                },
                confirmButton = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(
                            onClick = {
                                onRemoveFromTimeline(target)
                                itemToDelete = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Remove from Timeline (Keep File)")
                        }
                        Button(
                            onClick = {
                                onMoveScreenshotsToTrash(listOf(target))
                                itemToDelete = null
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Move File to Recycling Bin")
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { itemToDelete = null }) { Text("Cancel") }
                },
            )
        } else {
            AlertDialog(
                onDismissRequest = { itemToDelete = null },
                title = { Text("Delete voice note?") },
                text = {
                    Text("This permanently deletes \"${target.title}\" (${formatFileSize(target.fileSizeBytes)}) and its transcript & embeddings.")
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            onRemoveFromTimeline(target)
                            itemToDelete = null
                        },
                    ) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { itemToDelete = null }) { Text("Cancel") }
                },
            )
        }
    }

    // Batch Delete / Remove Dialog for Multi-Selection
    if (showBatchDeleteDialog && selectedIds.isNotEmpty()) {
        val selectedItems = items.filter { it.id in selectedIds }
        val selectedShots = selectedItems.filter { it.isScreenshot }
        val selectedVoices = selectedItems.filter { it.isVoiceNote }

        AlertDialog(
            onDismissRequest = { showBatchDeleteDialog = false },
            title = { Text("Remove ${selectedItems.size} selected item(s)?") },
            text = {
                Text(
                    buildString {
                        if (selectedShots.isNotEmpty() && selectedVoices.isNotEmpty()) {
                            append("Includes ${selectedShots.size} screenshot(s) and ${selectedVoices.size} voice note(s). ")
                            append("Voice notes will be deleted permanently. Choose whether to keep the screenshot files in Gallery or move them to the Recycling Bin.")
                        } else if (selectedShots.isNotEmpty()) {
                            append("Remove ${selectedShots.size} screenshot(s) from UsySnap's timeline while keeping the files in Gallery, or move the files to the system Recycling Bin.")
                        } else {
                            append("Permanently delete ${selectedVoices.size} voice note(s) along with their transcripts and embeddings?")
                        }
                    },
                )
            },
            confirmButton = {
                if (selectedShots.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(
                            onClick = {
                                onRemoveMultipleFromTimeline(selectedItems)
                                selectedIds = emptySet()
                                showBatchDeleteDialog = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Remove from Timeline (Keep Screenshot Files)")
                        }
                        Button(
                            onClick = {
                                onMoveScreenshotsToTrash(selectedItems)
                                selectedIds = emptySet()
                                showBatchDeleteDialog = false
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Move Screenshot Files to Recycling Bin")
                        }
                    }
                } else {
                    TextButton(
                        onClick = {
                            onRemoveMultipleFromTimeline(selectedItems)
                            selectedIds = emptySet()
                            showBatchDeleteDialog = false
                        },
                    ) {
                        Text("Delete ${selectedVoices.size}", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteDialog = false }) { Text("Cancel") }
            },
        )
    }

    // Full Detail / Screenshot Lightbox Dialog
    selectedDetailItem?.let { detail ->
        val latest = items.find { it.id == detail.id } ?: detail
        TimelineDetailDialog(
            item = latest,
            playbackState = playbackState,
            thumbFile = thumbFileFor(latest),
            onDismiss = { selectedDetailItem = null },
            onTogglePlay = { onTogglePlay(latest) },
            onSeek = { onSeek(latest, it) },
            onCopyText = { text ->
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("UsySnap text", text))
                onCopyFeedback("Copied text")
            },
            onShare = {
                onBuildShareIntent(latest)?.let { share ->
                    try { context.startActivity(Intent.createChooser(share, "Share capture")) } catch (_: Exception) {}
                }
            },
            onRename = {
                selectedDetailItem = null
                itemToRename = latest
            },
            onDelete = {
                selectedDetailItem = null
                itemToDelete = latest
            },
        )
    }
}

@Composable
private fun ManualIndexingBar(
    totalItems: Int,
    pendingCount: Int,
    hasGemma: Boolean,
    hasEmbed: Boolean,
    indexingState: IndexingState,
    isSearching: Boolean,
    onToggleIndexing: (Boolean) -> Unit,
    onOpenModelSettings: () -> Unit,
) {
    val modelsReady = hasGemma || hasEmbed
    val isCancelling = indexingState.isRunning && indexingState.isCancelling
    val hasError = !indexingState.isRunning &&
        indexingState.phase == IndexingPhase.ERROR &&
        !indexingState.lastError.isNullOrBlank()
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = when {
                isCancelling -> MaterialTheme.colorScheme.secondaryContainer
                indexingState.isRunning -> MaterialTheme.colorScheme.primaryContainer
                hasError -> MaterialTheme.colorScheme.errorContainer
                else -> MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            isCancelling -> "Cancelling indexing…"
                            indexingState.isRunning -> indexingState.phase.label
                            hasError -> "Indexing stopped with error"
                            !modelsReady -> "On-Device AI Models Not Set"
                            totalItems == 0 -> "Manual Indexing Ready"
                            pendingCount > 0 -> "$pendingCount of $totalItems pending indexing"
                            else -> "All $totalItems captures indexed"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (hasError) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    Text(
                        text = when {
                            isCancelling -> indexingState.currentDetail.ifBlank { "Stopping active model & freeing memory…" }
                            indexingState.isRunning -> indexingState.currentDetail
                            hasError -> indexingState.lastError.orEmpty()
                            !modelsReady -> "Add Gemma 4 E4B & EmbeddingGemma 2 in Settings (100% offline, zero idle battery)."
                            !hasGemma -> "EmbeddingGemma 2 ready · Add Gemma 4 E4B for transcription & Q&A."
                            !hasEmbed -> "Gemma 4 E4B ready · Add EmbeddingGemma 2 for semantic search."
                            pendingCount == 0 && totalItems > 0 -> "Up to date. Tap Insights to refresh Mind Space suggestions."
                            else -> "Runs only when you toggle it on. Models unload automatically when finished."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasError) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }

                if (!modelsReady) {
                    FilledTonalButton(onClick = onOpenModelSettings) {
                        Text("Models")
                    }
                } else if (isCancelling) {
                    FilledTonalButton(
                        onClick = {},
                        enabled = false,
                    ) {
                        Text("Stopping…")
                    }
                } else if (indexingState.isRunning) {
                    Button(
                        onClick = { onToggleIndexing(false) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_stop),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Stop")
                    }
                } else if (pendingCount > 0) {
                    Button(
                        onClick = { onToggleIndexing(false) },
                        enabled = !isSearching && totalItems > 0,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_sparkle),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Index ($pendingCount)")
                    }
                } else if (hasGemma && totalItems > 0) {
                    FilledTonalButton(
                        onClick = { onToggleIndexing(true) },
                        enabled = !isSearching,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_sparkle),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Insights")
                    }
                }
            }

            if (indexingState.isRunning) {
                if (!isCancelling && indexingState.totalCount > 1) {
                    LinearProgressIndicator(
                        progress = { indexingState.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp)),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp)),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MindSpaceSearchBar(
    searchState: SearchUiState,
    indexingRunning: Boolean,
    hasActiveChat: Boolean,
    savedChatsCount: Int,
    onQueryChange: (String) -> Unit,
    onSelectMode: (SearchModePreference) -> Unit,
    onSubmit: () -> Unit,
    onCancelSearch: () -> Unit,
    onClear: () -> Unit,
    onOpenChatHistory: () -> Unit,
) {
    val isTextMode = searchState.modePreference == SearchModePreference.TEXT_ONLY
    val aiBlockedByIndex = indexingRunning && !isTextMode
    val inputEnabled = !searchState.isSearching && !aiBlockedByIndex

    val predictedMode = remember(searchState.query, searchState.modePreference) {
        SearchIntentRouter.route(searchState.query, searchState.modePreference)
    }

    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (aiBlockedByIndex) {
                MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = searchState.query,
                onValueChange = onQueryChange,
                enabled = inputEnabled,
                singleLine = true,
                placeholder = {
                    Text(
                        when {
                            aiBlockedByIndex -> "AI search & chat paused while indexing…"
                            isTextMode -> "Filter timeline text (instant, no AI)…"
                            hasActiveChat -> "Start a new search or ask a follow-up…"
                            else -> "Search captures or ask Mind Space…"
                        },
                    )
                },
                leadingIcon = {
                    Icon(
                        painter = painterResource(
                            if (!isTextMode && predictedMode == ResolvedSearchMode.LLM_ANSWER) {
                                R.drawable.ic_sparkle
                            } else {
                                R.drawable.ic_search
                            },
                        ),
                        contentDescription = null,
                        tint = when {
                            aiBlockedByIndex -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                            !isTextMode && predictedMode == ResolvedSearchMode.LLM_ANSWER ->
                                MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (searchState.query.isNotEmpty() && !searchState.isSearching) {
                            IconButton(onClick = onClear) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = "Clear search",
                                )
                            }
                        }
                        if (!isTextMode) {
                            IconButton(
                                onClick = onSubmit,
                                enabled = searchState.query.isNotBlank() && inputEnabled,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_search),
                                    contentDescription = "Run search",
                                    tint = if (searchState.query.isNotBlank() && inputEnabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                                    },
                                )
                            }
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        if (inputEnabled) onSubmit()
                    },
                ),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                SearchModePreference.entries.forEach { mode ->
                    val modeAllowed = !searchState.isSearching &&
                        (!indexingRunning || mode == SearchModePreference.TEXT_ONLY)
                    FilterChip(
                        selected = searchState.modePreference == mode,
                        onClick = { onSelectMode(mode) },
                        enabled = modeAllowed,
                        label = { Text(mode.label) },
                    )
                }
                AssistChip(
                    onClick = onOpenChatHistory,
                    enabled = !searchState.isSearching,
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_history),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = {
                        Text(if (savedChatsCount > 0) "Chats ($savedChatsCount)" else "Chats")
                    },
                )
                if (searchState.query.isNotBlank() &&
                    searchState.modePreference == SearchModePreference.AUTO &&
                    !indexingRunning
                ) {
                    Text(
                        text = if (predictedMode == ResolvedSearchMode.LLM_ANSWER) {
                            "→ Gemma 4"
                        } else {
                            "→ Semantic"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 2.dp),
                    )
                }
            }

            if (aiBlockedByIndex) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "AI search & chat paused during indexing.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { onSelectMode(SearchModePreference.TEXT_ONLY) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("Use Text")
                        }
                    }
                }
            }

            if (searchState.isSearching && !hasActiveChat) {
                SearchProgressCancelBlock(
                    isCancelling = searchState.isCancelling,
                    progressMessage = searchState.progressMessage,
                    onCancel = onCancelSearch,
                )
            }
        }
    }
}

@Composable
private fun SearchProgressCancelBlock(
    isCancelling: Boolean,
    progressMessage: String,
    onCancel: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (isCancelling) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        contentColor = if (isCancelling) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isCancelling) "Cancelling query…" else "Running on-device AI…",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    if (progressMessage.isNotBlank()) {
                        Text(
                            text = progressMessage,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (isCancelling) {
                    FilledTonalButton(
                        onClick = {},
                        enabled = false,
                    ) {
                        Text("Stopping…")
                    }
                } else {
                    Button(
                        onClick = onCancel,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_stop),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Stop")
                    }
                }
            }
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp)),
            )
        }
    }
}

@Composable
private fun ActiveChatFullPage(
    session: ActiveChatSession,
    itemsById: Map<String, TimelineItem>,
    runtimeStatus: ModelRuntimeStatus,
    indexingRunning: Boolean,
    isSearching: Boolean,
    isCancelling: Boolean,
    progressMessage: String,
    pendingUserQuery: String?,
    onToggleSave: () -> Unit,
    onOpenHistory: () -> Unit,
    onCloseChat: () -> Unit,
    onUnloadWarmModels: () -> Unit,
    onSendFollowUp: (String) -> Unit,
    onCancelSearch: () -> Unit,
    onOpenItem: (TimelineItem) -> Unit,
) {
    val chatListState = rememberLazyListState()
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)

    // Total items in the chat LazyColumn (including a trailing bottom anchor item)
    val lastAnchorIndex = session.turns.size +
        (if (isSearching) 1 else 0) +
        (if (session.isContextFull) 1 else 0)

    // Auto-snap smoothly to the very bottom whenever a new turn arrives, follow-up runs/cancels, or context fills
    LaunchedEffect(session.id, session.turns.size, isSearching, isCancelling, session.isContextFull) {
        chatListState.animateScrollToItem(lastAnchorIndex)
    }

    // Keep the bottom of the conversation locked right above the rising composer throughout the keyboard animation
    LaunchedEffect(imeBottomPx, lastAnchorIndex) {
        if (imeBottomPx > 0) {
            chatListState.scrollToItem(lastAnchorIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        // Pinned Top Bar for the active chat
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        IconButton(onClick = onCloseChat, enabled = !isSearching) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_back),
                                contentDescription = "Back to Timeline",
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Mind Space Chat",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val contextPct = if (session.contextTokensUsed > 0 && session.contextMaxTokens > 0) {
                                ((session.contextTokensUsed * 100) / session.contextMaxTokens).coerceIn(1, 100)
                            } else {
                                0
                            }
                            Text(
                                text = buildString {
                                    append("${session.turns.size} turn${if (session.turns.size == 1) "" else "s"}")
                                    append(if (session.isSaved) " · Saved" else " · Not saved")
                                    if (session.isContextFull) {
                                        append(" · Context full")
                                    } else if (contextPct >= 50) {
                                        append(" · $contextPct% ctx")
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (session.isContextFull) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalButton(
                            onClick = onToggleSave,
                            enabled = !isSearching,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (session.isSaved) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark,
                                ),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(if (session.isSaved) "Saved" else "Save")
                        }
                        IconButton(onClick = onOpenHistory, enabled = !isSearching) {
                            Icon(
                                painter = painterResource(R.drawable.ic_history),
                                contentDescription = "Saved chat history",
                            )
                        }
                    }
                }

                if (runtimeStatus.loadedModel != LoadedModelKind.NONE) {
                    val isIdleWarm = runtimeStatus.busyReason == null && !indexingRunning && !isSearching
                    Row(
                        modifier = Modifier.padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .clickable(enabled = isIdleWarm) { onUnloadWarmModels() },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = when (runtimeStatus.loadedModel) {
                                        LoadedModelKind.GEMMA_LLM ->
                                            "Gemma 4 · ${runtimeStatus.activeBackend?.label ?: ""}" +
                                                if (isIdleWarm) " (Warm)" else ""
                                        LoadedModelKind.EMBEDDING_GEMMA ->
                                            "Embed · ${runtimeStatus.activeBackend?.label ?: ""}" +
                                                if (isIdleWarm) " (Warm)" else ""
                                        LoadedModelKind.NONE -> ""
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (isIdleWarm) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_close),
                                        contentDescription = "Unload warm model",
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Scrollable conversation thread (auto-snaps to bottom!)
        LazyColumn(
            state = chatListState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(session.turns, key = { "turn_${it.id}" }, contentType = { "chat_turn" }) { turn ->
                ChatTurnBlock(
                    turn = turn,
                    itemsById = itemsById,
                    onOpenItem = onOpenItem,
                )
            }

            if (isSearching) {
                item(key = "pending_turn", contentType = "pending_turn") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!pendingUserQuery.isNullOrBlank()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(start = 36.dp),
                                ) {
                                    Text(
                                        text = pendingUserQuery,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    )
                                }
                            }
                        }
                        SearchProgressCancelBlock(
                            isCancelling = isCancelling,
                            progressMessage = progressMessage,
                            onCancel = onCancelSearch,
                        )
                    }
                }
            }

            if (session.isContextFull) {
                item(key = "context_limit_card", contentType = "context_limit") {
                    Card(
                        shape = RoundedCornerShape(22.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "Context limit reached",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "This conversation has filled Gemma 4's ${session.contextMaxTokens}-token on-device context window. You can save it for later or start a new chat to keep asking questions.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Button(
                                onClick = onCloseChat,
                                enabled = !isSearching,
                            ) {
                                Text("Start New Chat")
                            }
                        }
                    }
                }
            }

            // Trailing anchor item so scrollToItem(lastAnchorIndex) snaps the very bottom of the last card into view
            item(key = "chat_bottom_anchor", contentType = "spacer") {
                Spacer(modifier = Modifier.height(1.dp))
            }
        }

        // Docked Bottom Follow-Up Composer (stays cleanly padded above keyboard)
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (session.isContextFull) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Chat context full (${session.contextMaxTokens} tok)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onCloseChat,
                        enabled = !isSearching,
                    ) {
                        Text("New Chat")
                    }
                }
            } else {
                ChatFollowUpComposer(
                    isSearching = isSearching,
                    indexingRunning = indexingRunning,
                    onSendFollowUp = onSendFollowUp,
                )
            }
        }
    }
}

@Composable
private fun ChatTurnBlock(
    turn: ChatTurn,
    itemsById: Map<String, TimelineItem>,
    onOpenItem: (TimelineItem) -> Unit,
) {
    val citedItems = remember(turn.citedItemIds, itemsById) {
        turn.citedItemIds.mapNotNull { itemsById[it] }
    }
    val structured = remember(turn, citedItems) {
        StructuredMindAnswer(
            answer = turn.answer,
            keyPoints = turn.keyPoints,
            datesOrTimes = turn.datesOrTimes,
            locations = turn.locations,
            citedItems = citedItems,
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(start = 36.dp),
            ) {
                Text(
                    text = turn.userQuery,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }

        val visibleNote = turn.statusNote?.takeUnless {
            it.equals("Follow-up answered via warm KV cache", ignoreCase = true)
        }
        StructuredAnswerCard(
            answer = structured,
            temporalLabel = turn.temporalLabel,
            statusNote = visibleNote,
            onOpenItem = onOpenItem,
        )
    }
}

@Composable
private fun ChatFollowUpComposer(
    isSearching: Boolean,
    indexingRunning: Boolean,
    onSendFollowUp: (String) -> Unit,
) {
    var followUpText by rememberSaveable { mutableStateOf("") }
    val enabled = !isSearching && !indexingRunning

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = followUpText,
            onValueChange = { followUpText = it },
            enabled = enabled,
            singleLine = true,
            placeholder = {
                Text(
                    when {
                        indexingRunning -> "Follow-ups paused while indexing…"
                        isSearching -> "Waiting for Gemma 4…"
                        else -> "Ask a follow-up question…"
                    },
                )
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(
                onSend = {
                    val trimmed = followUpText.trim()
                    if (trimmed.isNotEmpty() && enabled) {
                        followUpText = ""
                        onSendFollowUp(trimmed)
                    }
                },
            ),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.weight(1f),
        )
        Button(
            onClick = {
                val trimmed = followUpText.trim()
                if (trimmed.isNotEmpty() && enabled) {
                    followUpText = ""
                    onSendFollowUp(trimmed)
                }
            },
            enabled = enabled && followUpText.isNotBlank(),
        ) {
            Text("Ask")
        }
    }
}

@Composable
private fun SavedChatsFullPage(
    savedChats: List<SavedChat>,
    onBack: () -> Unit,
    onOpenChat: (SavedChat) -> Unit,
    onDeleteChat: (String) -> Unit,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val trimmedQuery = searchQuery.trim()

    val filteredChats = remember(savedChats, trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            savedChats.map { it to null as String? }
        } else {
            val qLower = trimmedQuery.lowercase()
            savedChats.mapNotNull { chat ->
                if (chat.title.lowercase().contains(qLower)) {
                    chat to chat.turns.lastOrNull()?.answer
                } else {
                    val matchingTurn = chat.turns.firstOrNull { turn ->
                        turn.userQuery.lowercase().contains(qLower) ||
                            turn.answer.lowercase().contains(qLower) ||
                            turn.keyPoints.any { it.lowercase().contains(qLower) }
                    }
                    if (matchingTurn != null) {
                        val snippet = if (matchingTurn.userQuery.lowercase().contains(qLower)) {
                            "Q: ${matchingTurn.userQuery}"
                        } else {
                            matchingTurn.answer
                        }
                        chat to snippet
                    } else {
                        null
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_back),
                            contentDescription = "Back",
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Saved Chats",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "${savedChats.size} saved conversation${if (savedChats.size == 1) "" else "s"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    placeholder = { Text("Search saved chats…") },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_search),
                            contentDescription = null,
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = "Clear chat search",
                                )
                            }
                        }
                    },
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp),
                )
            }
        }

        if (filteredChats.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(
                            if (trimmedQuery.isNotEmpty()) R.drawable.ic_search else R.drawable.ic_history,
                        ),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(40.dp),
                    )
                    Text(
                        text = if (trimmedQuery.isNotEmpty()) "No matching saved chats" else "No saved chats yet",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (trimmedQuery.isNotEmpty()) {
                            "No saved chat titles, questions, or answers matched \"$trimmedQuery\"."
                        } else {
                            "Mind Space chats are temporary by default. Tap Save on any chat to keep it here and continue later."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filteredChats, key = { it.first.id }, contentType = { "saved_chat" }) { (chat, snippet) ->
                    val dateText = remember(chat.updatedAtEpochMs) {
                        FULL_DATE_FORMAT.format(
                            Instant.ofEpochMilli(chat.updatedAtEpochMs).atZone(ZoneId.systemDefault()),
                        )
                    }
                    val preview = snippet ?: chat.turns.lastOrNull()?.answer.orEmpty()
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .clickable { onOpenChat(chat) },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = chat.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (preview.isNotBlank()) {
                                    Text(
                                        text = preview,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = "$dateText · ${chat.turns.size} turn${if (chat.turns.size == 1) "" else "s"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            IconButton(onClick = { onDeleteChat(chat.id) }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete),
                                    contentDescription = "Delete saved chat",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StructuredAnswerCard(
    answer: StructuredMindAnswer,
    temporalLabel: String?,
    statusNote: String? = null,
    onOpenItem: (TimelineItem) -> Unit,
) {
    ElevatedCard(
        shape = RoundedCornerShape(26.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_sparkle),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "Mind Space Answer",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                if (!temporalLabel.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondary,
                        contentColor = MaterialTheme.colorScheme.onSecondary,
                    ) {
                        Text(
                            text = temporalLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
            }

            Text(
                text = answer.answer,
                style = MaterialTheme.typography.bodyLarge,
            )

            if (answer.keyPoints.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    answer.keyPoints.forEach { pt ->
                        Text(
                            text = "• $pt",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            if (answer.datesOrTimes.isNotEmpty() || answer.locations.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    answer.datesOrTimes.forEach { time ->
                        InfoBadge("Time: $time")
                    }
                    answer.locations.forEach { place ->
                        InfoBadge("Place: $place")
                    }
                }
            }

            if (answer.citedItems.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.15f))
                Text(
                    text = "Sources",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    answer.citedItems.forEach { item ->
                        AssistChip(
                            onClick = { onOpenItem(item) },
                            label = {
                                Text(
                                    text = item.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(
                                        if (item.isVoiceNote) R.drawable.ic_waveform else R.drawable.ic_screenshot,
                                    ),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        )
                    }
                }
            }

            if (!statusNote.isNullOrBlank()) {
                Text(
                    text = statusNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.72f),
                )
            }
        }
    }
}

@Composable
private fun SuggestionsSection(
    suggestions: List<TimelineSuggestion>,
    itemsById: Map<String, TimelineItem>,
    onDismiss: (String) -> Unit,
    onOpenSourceItem: (TimelineItem) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_sparkle),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "From Your Recent Captures",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
        }

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(suggestions, key = { it.id }) { suggestion ->
                val primarySource = suggestion.sourceItemIds.firstOrNull()?.let { itemsById[it] }
                val cardBg = when (suggestion.category) {
                    SuggestionCategory.ACTION_ITEM -> MaterialTheme.colorScheme.primaryContainer
                    SuggestionCategory.UPCOMING -> MaterialTheme.colorScheme.tertiaryContainer
                    SuggestionCategory.LOCATION -> MaterialTheme.colorScheme.secondaryContainer
                    SuggestionCategory.IDEA, SuggestionCategory.NOTE -> MaterialTheme.colorScheme.surfaceContainerHigh
                }
                val cardFg = when (suggestion.category) {
                    SuggestionCategory.ACTION_ITEM -> MaterialTheme.colorScheme.onPrimaryContainer
                    SuggestionCategory.UPCOMING -> MaterialTheme.colorScheme.onTertiaryContainer
                    SuggestionCategory.LOCATION -> MaterialTheme.colorScheme.onSecondaryContainer
                    SuggestionCategory.IDEA, SuggestionCategory.NOTE -> MaterialTheme.colorScheme.onSurface
                }
                val badgeBg = when (suggestion.category) {
                    SuggestionCategory.ACTION_ITEM -> MaterialTheme.colorScheme.primary
                    SuggestionCategory.UPCOMING -> MaterialTheme.colorScheme.tertiary
                    SuggestionCategory.LOCATION -> MaterialTheme.colorScheme.secondary
                    SuggestionCategory.IDEA, SuggestionCategory.NOTE -> MaterialTheme.colorScheme.surfaceContainerHighest
                }
                val badgeFg = when (suggestion.category) {
                    SuggestionCategory.ACTION_ITEM -> MaterialTheme.colorScheme.onPrimary
                    SuggestionCategory.UPCOMING -> MaterialTheme.colorScheme.onTertiary
                    SuggestionCategory.LOCATION -> MaterialTheme.colorScheme.onSecondary
                    SuggestionCategory.IDEA, SuggestionCategory.NOTE -> MaterialTheme.colorScheme.onSurface
                }

                Card(
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = cardBg,
                        contentColor = cardFg,
                    ),
                    modifier = Modifier
                        .width(268.dp)
                        .clickable(enabled = primarySource != null) {
                            primarySource?.let { onOpenSourceItem(it) }
                        },
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = badgeBg,
                                contentColor = badgeFg,
                            ) {
                                Text(
                                    text = suggestion.category.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                                )
                            }
                            IconButton(
                                onClick = { onDismiss(suggestion.id) },
                                modifier = Modifier.size(26.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = "Dismiss suggestion",
                                    tint = cardFg,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                        Text(
                            text = suggestion.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = suggestion.detail,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!suggestion.timeHint.isNullOrBlank() || !suggestion.locationHint.isNullOrBlank()) {
                            val hintLine = listOfNotNull(
                                suggestion.timeHint?.let { "When: $it" },
                                suggestion.locationHint?.let { "Where: $it" },
                            ).joinToString(" · ")
                            Text(
                                text = hintLine,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimelineEntryCard(
    item: TimelineItem,
    playbackState: PlaybackState,
    thumbFile: File?,
    matchBadge: String?,
    isIndexingRunning: Boolean,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    onTogglePlay: () -> Unit,
    onSeek: (Float) -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val isCurrent = playbackState.noteId == item.id
    val isPlaying = isCurrent && playbackState.isPlaying
    val progress = if (isCurrent) playbackState.progress else 0f
    val elapsedMs = if (isCurrent) playbackState.positionMs else 0L

    Card(
        shape = RoundedCornerShape(24.dp),
        border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (isSelected) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(46.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(R.drawable.ic_check_circle),
                                contentDescription = "Selected",
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                } else if (item.isVoiceNote) {
                    FilledTonalIconButton(
                        onClick = if (isSelectionMode) onClick else onTogglePlay,
                        modifier = Modifier.size(46.dp),
                    ) {
                        Icon(
                            painter = painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                            contentDescription = if (isPlaying) "Pause" else "Play",
                        )
                    }
                } else {
                    // Use a lean tonal badge here so we only decode ONE thumbnail bitmap per screenshot card
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(46.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(R.drawable.ic_screenshot),
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }

                val formattedDate = remember(item.createdAtEpochMs) {
                    FULL_DATE_FORMAT.format(
                        Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            append(formattedDate)
                            if (item.isVoiceNote) {
                                append(" · ")
                                append(
                                    if (isPlaying) {
                                        "${formatDuration(elapsedMs)} / ${formatDuration(item.durationMs)}"
                                    } else {
                                        formatDuration(item.durationMs)
                                    },
                                )
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                StatusPill(
                    status = item.processingStatus,
                    matchBadge = matchBadge,
                    isIndexingRunning = isIndexingRunning,
                )
            }

            // Voice waveform OR wide screenshot preview
            if (item.isVoiceNote) {
                val activeColor = MaterialTheme.colorScheme.primary
                val inactiveColor = MaterialTheme.colorScheme.outlineVariant
                val peaks = remember(item.id, item.audioMeta?.waveformPeaks) {
                    val raw = item.audioMeta?.waveformPeaks.orEmpty()
                    if (raw.isNotEmpty()) raw else List(36) { 0.25f }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .pointerInput(item.id) {
                            detectTapGestures { offset ->
                                if (size.width > 0) {
                                    onSeek((offset.x / size.width.toFloat()).coerceIn(0f, 1f))
                                }
                            }
                        },
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val count = peaks.size.coerceAtLeast(1)
                        val gap = 3.dp.toPx()
                        val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2.dp.toPx())
                        val midY = size.height / 2f
                        val radius = CornerRadius(barWidth / 2f, barWidth / 2f)

                        peaks.forEachIndexed { idx, peak ->
                            val frac = idx.toFloat() / count.toFloat()
                            val h = (size.height * peak.coerceIn(0.12f, 1f)).coerceAtLeast(4.dp.toPx())
                            val x = idx * (barWidth + gap)
                            drawRoundRect(
                                color = if (isPlaying && frac <= progress) activeColor else inactiveColor,
                                topLeft = Offset(x, midY - h / 2f),
                                size = Size(barWidth, h),
                                cornerRadius = radius,
                            )
                        }
                    }
                }
            } else {
                ScreenshotThumbnailBox(
                    item = item,
                    thumbFile = thumbFile,
                    maxEdgePx = 720,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(176.dp)
                        .clip(RoundedCornerShape(16.dp)),
                )
            }

            // AI summary / transcript snippet
            val previewText = item.summary?.takeIf { it.isNotBlank() } ?: item.contentText?.take(220)
            if (!previewText.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (!item.summary.isNullOrBlank()) {
                            Text(
                                text = item.summary,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (!item.contentText.isNullOrBlank()) {
                            Text(
                                text = item.contentText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else if (!item.processingError.isNullOrBlank()) {
                Text(
                    text = "Error: ${item.processingError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // Tags, audio specs, or extracted time/location hints
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                item.tags.take(4).forEach { tag ->
                    InfoBadge("#$tag")
                }
                item.signals.datesOrTimes.take(1).forEach { time ->
                    InfoBadge(time)
                }
                item.signals.locations.take(1).forEach { place ->
                    InfoBadge(place)
                }
                if (item.isVoiceNote) {
                    item.audioMeta?.let { meta ->
                        InfoBadge(meta.audioSource.shortLabel)
                        InfoBadge(meta.encoding.shortLabel)
                    }
                }
                Text(
                    text = formatFileSize(item.fileSizeBytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(
                        onClick = onShare,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_share),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Share")
                    }
                    TextButton(
                        onClick = onRename,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_edit),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Rename")
                    }
                }
                TextButton(
                    onClick = onDelete,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (item.isScreenshot) "Remove" else "Delete",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactGalleryTile(
    item: TimelineItem,
    thumbFile: File?,
    isPlaying: Boolean,
    isSelected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onTogglePlay: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        Box {
            Column {
                if (item.isScreenshot) {
                    ScreenshotThumbnailBox(
                        item = item,
                        thumbFile = thumbFile,
                        maxEdgePx = 480,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1.05f),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1.05f)
                            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalIconButton(onClick = onTogglePlay) {
                                Icon(
                                    painter = painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                                    contentDescription = if (isPlaying) "Pause" else "Play",
                                )
                            }
                            Text(
                                text = formatDuration(item.durationMs),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = TIME_ONLY_FORMAT.format(
                            Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
                        ) + if (item.isIndexed) " · Indexed" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (isSelected) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(26.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check_circle),
                            contentDescription = "Selected",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenshotThumbnailBox(
    item: TimelineItem,
    thumbFile: File?,
    modifier: Modifier = Modifier,
    maxEdgePx: Int = 400,
) {
    val context = LocalContext.current
    var bitmap by remember(item.id, thumbFile?.path, item.mediaUri, maxEdgePx) {
        mutableStateOf<ImageBitmap?>(null)
    }

    LaunchedEffect(item.id, thumbFile?.path, item.mediaUri, maxEdgePx) {
        bitmap = ThumbnailLoader.loadThumbnail(
            context = context,
            cacheKey = item.id,
            thumbFile = thumbFile,
            mediaUri = item.mediaUri,
            maxEdgePx = maxEdgePx,
        )
    }

    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_screenshot),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimelineDetailDialog(
    item: TimelineItem,
    playbackState: PlaybackState,
    thumbFile: File?,
    onDismiss: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Float) -> Unit,
    onCopyText: (String) -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    var fullBitmap by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(item.id) {
        if (item.isScreenshot) {
            fullBitmap = ThumbnailLoader.loadFullImage(
                context = context,
                mediaUri = item.mediaUri,
                fallbackThumbFile = thumbFile,
            )
        }
    }

    val isCurrent = playbackState.noteId == item.id
    val isPlaying = isCurrent && playbackState.isPlaying

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .heightIn(max = 720.dp),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = FULL_DATE_FORMAT.format(
                                Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(painter = painterResource(R.drawable.ic_close), contentDescription = "Close")
                    }
                }

                if (item.isScreenshot) {
                    fullBitmap?.let { bmp ->
                        Image(
                            bitmap = bmp,
                            contentDescription = item.title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                        )
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        FilledTonalButton(onClick = onTogglePlay) {
                            Icon(
                                painter = painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isPlaying) "Pause" else "Play (${formatDuration(item.durationMs)})")
                        }
                        if (isCurrent && playbackState.durationMs > 0L) {
                            Text(
                                text = "${formatDuration(playbackState.positionMs)} / ${formatDuration(playbackState.durationMs)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                if (!item.summary.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = item.summary,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                if (!item.contentText.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (item.isVoiceNote) "Gemma 4 Transcript" else "Extracted Text & Context",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        TextButton(onClick = { onCopyText(item.contentText) }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_copy),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Copy")
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = item.contentText,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                if (!item.signals.isEmpty) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        item.signals.actionItems.forEach { InfoBadge("To-Do: $it") }
                        item.signals.datesOrTimes.forEach { InfoBadge("Time: $it") }
                        item.signals.locations.forEach { InfoBadge("Place: $it") }
                        item.signals.ideas.forEach { InfoBadge("Idea: $it") }
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = onShare) { Text("Share") }
                        OutlinedButton(onClick = onRename) { Text("Rename") }
                    }
                    TextButton(onClick = onDelete) {
                        Text(
                            text = if (item.isScreenshot) "Remove…" else "Delete",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(
    status: ProcessingStatus,
    matchBadge: String?,
    isIndexingRunning: Boolean,
) {
    val label: String
    val containerColor: androidx.compose.ui.graphics.Color
    val contentColor: androidx.compose.ui.graphics.Color
    when {
        matchBadge != null -> {
            label = matchBadge
            containerColor = MaterialTheme.colorScheme.primaryContainer
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        status == ProcessingStatus.COMPLETED -> {
            label = "Indexed"
            containerColor = MaterialTheme.colorScheme.primaryContainer
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        status == ProcessingStatus.PROCESSING -> {
            if (isIndexingRunning) {
                label = "Indexing…"
                containerColor = MaterialTheme.colorScheme.tertiaryContainer
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
            } else {
                label = "Pending"
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest
                contentColor = MaterialTheme.colorScheme.onSurface
            }
        }
        status == ProcessingStatus.QUEUED -> {
            label = if (isIndexingRunning) "Embedding…" else "Needs embed"
            containerColor = MaterialTheme.colorScheme.secondaryContainer
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        }
        status == ProcessingStatus.FAILED -> {
            label = "Failed"
            containerColor = MaterialTheme.colorScheme.errorContainer
            contentColor = MaterialTheme.colorScheme.onErrorContainer
        }
        else -> {
            label = "Pending"
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest
            contentColor = MaterialTheme.colorScheme.onSurface
        }
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun InfoBadge(text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    val tenths = ((ms % 1000L) / 100L).coerceAtLeast(0L)
    return if (mins > 0L) "%d:%02d".format(mins, secs) else "%d.%ds".format(secs, tenths)
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
