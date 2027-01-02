package uk.usyless.usysnap.ui.screens

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isFinite
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.ProcessingStatus
import uk.usyless.usysnap.data.RequiredModelsStatus
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
import uk.usyless.usysnap.data.TimelineSuggestion
import uk.usyless.usysnap.data.checkRequiredModels
import uk.usyless.usysnap.data.countUnindexedItems
import uk.usyless.usysnap.system.DateTimeHintParser
import uk.usyless.usysnap.system.ScheduleIntentHelper
import uk.usyless.usysnap.ui.SearchUiState
import uk.usyless.usysnap.ui.ThumbnailLoader
import uk.usyless.usysnap.ui.TimelineDisplayRow
import uk.usyless.usysnap.ui.TimelineDisplayState
import uk.usyless.usysnap.ui.TimelineFilter
import uk.usyless.usysnap.ui.components.TimelineFastScrollbar
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val TIME_ONLY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
internal val TIMELINE_FULL_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d · HH:mm")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TimelineScreen(
    items: List<TimelineItem>,
    hasLoadedTimeline: Boolean,
    displayState: TimelineDisplayState,
    activeFilter: TimelineFilter,
    galleryGridMode: Boolean,
    suggestions: List<TimelineSuggestion>,
    hiddenSuggestionsCount: Int,
    settings: AppSettings,
    playbackStateFlow: StateFlow<PlaybackState>,
    recordingState: LiveRecordingState,
    indexingState: IndexingState,
    runtimeStatus: ModelRuntimeStatus,
    searchState: SearchUiState,
    savedChatsCount: Int,
    thumbFileFor: (TimelineItem) -> File?,
    onSelectFilter: (TimelineFilter) -> Unit,
    onToggleGalleryGridMode: () -> Unit,
    onPickGalleryPhotos: () -> Unit,
    onAddTextNote: (String?, String) -> Unit,
    onUpdateSearchQuery: (String) -> Unit,
    onSelectSearchMode: (SearchModePreference) -> Unit,
    onSubmitSearch: (String?, SearchModePreference?) -> Unit,
    onCancelSearch: () -> Unit,
    onClearSearch: () -> Unit,
    onOpenChatHistory: () -> Unit,
    onOpenInsights: () -> Unit,
    onUnloadWarmModels: () -> Unit,
    onToggleIndexing: (Boolean) -> Unit,
    onTogglePlay: (TimelineItem) -> Unit,
    onSeek: (TimelineItem, Float) -> Unit,
    onOpenDetail: (TimelineItem) -> Unit,
    onRequestRename: (TimelineItem) -> Unit,
    onRequestDelete: (TimelineItem) -> Unit,
    onRemoveMultipleFromTimeline: (List<TimelineItem>) -> Unit,
    onMoveScreenshotsToTrash: (List<TimelineItem>) -> Unit,
    onBuildShareIntent: (TimelineItem) -> Intent?,
    onBuildMultiShareIntent: (List<TimelineItem>) -> Intent?,
    onOpenModelSettings: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val haptics = LocalHapticFeedback.current
    val listState = rememberLazyListState()

    // Emits ONLY when the active playing note ID starts/stops (0 Hz during playback!),
    // preventing 25 Hz recomposition across the entire timeline list.
    val playingNoteId by remember(playbackStateFlow) {
        playbackStateFlow
            .map { if (it.isPlaying) it.noteId else null }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)

    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showBatchDeleteDialog by remember { mutableStateOf(false) }
    var showWriteNoteDialog by remember { mutableStateOf(false) }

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

    fun toggleSelection(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun startSelection(id: String) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        selectedIds = selectedIds + id
    }

    val requiredModels = remember(
        settings.gemmaModelPath,
        settings.embeddingModelPath,
        settings.embeddingModelName,
        settings.embeddingModelInfoJson,
        settings.parakeetModelPath,
    ) {
        checkRequiredModels(settings)
    }
    val pendingCount = remember(
        items,
        settings.gemmaModelSignature,
        settings.embeddingModelSignature,
        settings.parakeetModelSignature,
        requiredModels,
    ) {
        countUnindexedItems(
            items = items,
            settings = settings,
            hasGemmaModel = requiredModels.hasGemma,
            hasEmbedModel = requiredModels.hasValidEmbed,
            hasParakeetModel = requiredModels.hasParakeet,
        )
    }

    val searchResult = searchState.result
    val isTextFilterActive = searchState.modePreference == SearchModePreference.TEXT_ONLY &&
        searchState.query.isNotBlank()
    val isShowingAiSearchResults = !isTextFilterActive &&
        searchResult != null &&
        searchResult.structuredAnswer == null &&
        searchState.query.isNotBlank()
    val liveSearchHits = remember(searchResult?.hits, items) {
        val rawHits = searchResult?.hits.orEmpty()
        if (rawHits.isEmpty()) {
            emptyList()
        } else {
            val itemsById = items.associateBy { it.id }
            rawHits.mapNotNull { hit ->
                itemsById[hit.item.id]?.let { live -> hit.copy(item = live) }
            }
        }
    }

    val filteredTimeline = displayState.filteredItems
    val displayRows = displayState.displayRows
    val rowDateLabels = displayState.rowDateLabels

    // Calculate the exact LazyColumn index where timeline rows begin (for accurate date scrollbar mapping)
    val showSuggestionsStrip = !isShowingAiSearchResults && !isTextFilterActive && suggestions.isNotEmpty()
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

    // Back gesture exits multi-selection or direct AI search results; otherwise leaves root back
    // unhandled so ColorOS 17 runs native predictive back-to-home.
    BackHandler(enabled = isSelectionMode || isShowingAiSearchResults) {
        if (isSelectionMode) {
            selectedIds = emptySet()
        } else if (isShowingAiSearchResults && !searchState.isSearching) {
            onClearSearch()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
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
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                val subtitleParts = remember(items) {
                                    val voice = items.count { it.isVoiceNote }
                                    val shots = items.count { it.isScreenshot }
                                    val photos = items.count { it.isPhoto }
                                    val notes = items.count { it.isTextNote }
                                    buildList {
                                        if (voice > 0 || items.isEmpty()) add("$voice voice")
                                        if (shots > 0 || items.isEmpty()) add("$shots screenshots")
                                        if (photos > 0) add("$photos photos")
                                        if (notes > 0) add("$notes notes")
                                    }.joinToString(" · ")
                                }
                                Text(
                                    text = subtitleParts,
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
                                                LoadedModelKind.PARAKEET_ASR ->
                                                    "Parakeet · ${runtimeStatus.activeBackend?.label ?: ""}" +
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

                        // Quick manual capture buttons: Write Text Note & Import Gallery Photo(s)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { showWriteNoteDialog = true },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_note),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Write Note")
                            }
                            FilledTonalButton(
                                onClick = onPickGalleryPhotos,
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_photo),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Import Photo")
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
                    requiredModels = requiredModels,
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
                    savedChatsCount = savedChatsCount,
                    insightsCount = suggestions.size,
                    onQueryChange = onUpdateSearchQuery,
                    onSelectMode = onSelectSearchMode,
                    onSubmit = {
                        focusManager.clearFocus()
                        onSubmitSearch(null, null)
                    },
                    onCancelSearch = onCancelSearch,
                    onClear = {
                        focusManager.clearFocus()
                        onClearSearch()
                    },
                    onOpenChatHistory = onOpenChatHistory,
                    onOpenInsights = onOpenInsights,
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
                                append("Matching Entries (${liveSearchHits.size})")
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

                if (liveSearchHits.isEmpty()) {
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
                        liveSearchHits,
                        key = { "hit_${it.item.id}" },
                        contentType = { if (it.item.isVoiceNote) "voice_card" else "shot_card" },
                    ) { hit ->
                        val isSelected = hit.item.id in selectedIds
                        val thumbFile = remember(hit.item.id, hit.item.thumbFileName, hit.item.localImageFileName) {
                            thumbFileFor(hit.item)
                        }
                        TimelineEntryCard(
                            item = hit.item,
                            isThisItemPlaying = playingNoteId == hit.item.id,
                            playbackStateFlow = playbackStateFlow,
                            thumbFile = thumbFile,
                            matchBadge = "%.0f%% match".format((hit.score * 100f).coerceIn(1f, 99f)),
                            isIndexingRunning = indexingState.isRunning,
                            isSelected = isSelected,
                            isSelectionMode = isSelectionMode,
                            onTogglePlay = { onTogglePlay(hit.item) },
                            onSeek = { onSeek(hit.item, it) },
                            onClick = {
                                if (isSelectionMode) toggleSelection(hit.item.id) else onOpenDetail(hit.item)
                            },
                            onLongClick = { startSelection(hit.item.id) },
                            onShare = {
                                onBuildShareIntent(hit.item)?.let { share ->
                                    try { context.startActivity(Intent.createChooser(share, "Share capture")) } catch (_: Exception) {}
                                }
                            },
                            onRename = { onRequestRename(hit.item) },
                            onDelete = { onRequestDelete(hit.item) },
                        )
                    }
                }
            } else {
                // Compact Insights Entry Banner (opens dedicated InsightsActivity)
                if (showSuggestionsStrip) {
                    item(key = "suggestions_strip", contentType = "suggestions") {
                        InsightsEntryBanner(
                            suggestions = suggestions,
                            hiddenCount = hiddenSuggestionsCount,
                            onClick = onOpenInsights,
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
                                    onClick = { onSelectFilter(filter) },
                                    label = { Text(filter.label) },
                                )
                            }
                        }
                        IconButton(onClick = onToggleGalleryGridMode) {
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
                    if (hasLoadedTimeline || items.isNotEmpty() || isTextFilterActive) {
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
                                                "Use the Snap Key to capture screenshots or voice notes, or add one above."
                                            else -> "Switch filters above to see your other captures."
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (!requiredModels.allReady && items.isEmpty()) {
                                        FilledTonalButton(onClick = onOpenModelSettings) {
                                            Text("Set Up AI Models")
                                        }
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
                                        val thumbFile = remember(entry.id, entry.thumbFileName, entry.localImageFileName) {
                                            thumbFileFor(entry)
                                        }
                                        CompactGalleryTile(
                                            item = entry,
                                            thumbFile = thumbFile,
                                            isPlaying = playingNoteId == entry.id,
                                            isSelected = entry.id in selectedIds,
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                if (isSelectionMode) toggleSelection(entry.id) else onOpenDetail(entry)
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
                                val thumbFile = remember(entry.id, entry.thumbFileName, entry.localImageFileName) {
                                    thumbFileFor(entry)
                                }
                                TimelineEntryCard(
                                    item = entry,
                                    isThisItemPlaying = playingNoteId == entry.id,
                                    playbackStateFlow = playbackStateFlow,
                                    thumbFile = thumbFile,
                                    matchBadge = null,
                                    isIndexingRunning = indexingState.isRunning,
                                    isSelected = entry.id in selectedIds,
                                    isSelectionMode = isSelectionMode,
                                    onTogglePlay = { onTogglePlay(entry) },
                                    onSeek = { onSeek(entry, it) },
                                    onClick = {
                                        if (isSelectionMode) toggleSelection(entry.id) else onOpenDetail(entry)
                                    },
                                    onLongClick = { startSelection(entry.id) },
                                    onShare = {
                                        onBuildShareIntent(entry)?.let { share ->
                                            try { context.startActivity(Intent.createChooser(share, "Share capture")) } catch (_: Exception) {}
                                        }
                                    },
                                    onRename = { onRequestRename(entry) },
                                    onDelete = { onRequestDelete(entry) },
                                )
                            }
                        }
                    }
                }
            }

            item(key = "bottom_spacer", contentType = "spacer") { Spacer(modifier = Modifier.height(10.dp)) }
        }

        // Draggable Date Fast Scrollbar (active when viewing timeline list/grid or text-filtered timeline)
        if (!isShowingAiSearchResults && rowDateLabels.isNotEmpty()) {
            TimelineFastScrollbar(
                listState = listState,
                timelineStartIndex = timelineStartIndex,
                rowDateLabels = rowDateLabels,
                layoutResetKey = Triple(activeFilter, galleryGridMode, isTextFilterActive),
            )
        }
    }

    // Write Text Note dialog
    if (showWriteNoteDialog) {
        var noteTitle by remember { mutableStateOf("") }
        var noteBody by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showWriteNoteDialog = false },
            title = { Text("Write Note") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = noteTitle,
                        onValueChange = { noteTitle = it },
                        singleLine = true,
                        label = { Text("Title (optional)") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = noteBody,
                        onValueChange = { noteBody = it },
                        minLines = 3,
                        maxLines = 8,
                        label = { Text("Message") },
                        placeholder = { Text("Write a note, reminder, idea, or memo…") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onAddTextNote(noteTitle.takeIf { it.isNotBlank() }, noteBody)
                        showWriteNoteDialog = false
                    },
                    enabled = noteBody.isNotBlank(),
                ) { Text("Add to Timeline") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteNoteDialog = false }) { Text("Cancel") }
            },
        )
    }

    // Batch Delete / Remove Dialog for Multi-Selection
    if (showBatchDeleteDialog && selectedIds.isNotEmpty()) {
        val selectedItems = items.filter { it.id in selectedIds }
        val selectedExternalShots = selectedItems.filter { it.hasExternalMediaUri }
        val selectedOthers = selectedItems.filter { !it.hasExternalMediaUri }

        AlertDialog(
            onDismissRequest = { showBatchDeleteDialog = false },
            title = { Text("Remove ${selectedItems.size} selected item(s)?") },
            text = {
                Text(
                    buildString {
                        if (selectedExternalShots.isNotEmpty() && selectedOthers.isNotEmpty()) {
                            append("Includes ${selectedExternalShots.size} Gallery screenshot(s) and ${selectedOthers.size} other item(s). ")
                            append("Timeline-only items (voice notes, text notes, private screenshots, and imported photo copies) will be deleted from UsySnap (original gallery photos stay untouched). Choose whether to keep the Gallery screenshot files or move them to the Recycling Bin.")
                        } else if (selectedExternalShots.isNotEmpty()) {
                            append("Remove ${selectedExternalShots.size} screenshot(s) from UsySnap's timeline while keeping the files in Gallery, or move the files to the system Recycling Bin.")
                        } else {
                            append("Delete ${selectedOthers.size} selected item(s) along with their AI summaries and embeddings? (Original gallery photos stay untouched.)")
                        }
                    },
                )
            },
            confirmButton = {
                if (selectedExternalShots.isNotEmpty()) {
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
                        Text("Delete ${selectedOthers.size}", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
internal fun RenameTimelineItemDialog(
    item: TimelineItem,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(item.id) { mutableStateOf(item.title) }
    AlertDialog(
        onDismissRequest = onDismiss,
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
            TextButton(onClick = { onConfirm(text) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun DeleteTimelineItemDialog(
    item: TimelineItem,
    onDismiss: () -> Unit,
    onRemoveFromTimeline: () -> Unit,
    onMoveToTrash: () -> Unit,
) {
    if (item.hasExternalMediaUri) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Remove screenshot?") },
            text = {
                Text("You can remove \"${item.title}\" from UsySnap's timeline while keeping the original image in Gallery, or move the actual screenshot file to the system Recycling Bin.")
            },
            confirmButton = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalButton(
                        onClick = onRemoveFromTimeline,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Remove from Timeline (Keep File)")
                    }
                    Button(
                        onClick = onMoveToTrash,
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
                TextButton(onClick = onDismiss) { Text("Cancel") }
            },
        )
    } else {
        val deleteTitle = when {
            item.isScreenshot -> "Delete screenshot?"
            item.isPhoto -> "Remove imported photo?"
            item.isTextNote -> "Delete text note?"
            else -> "Delete voice note?"
        }
        val deleteBody = when {
            item.isScreenshot ->
                "This permanently deletes \"${item.title}\" (${formatTimelineFileSize(item.fileSizeBytes)}) and its AI summary & embeddings from UsySnap."
            item.isPhoto ->
                "This removes \"${item.title}\" and its AI index from UsySnap. Your original photo in Gallery is untouched."
            item.isTextNote ->
                "This permanently deletes \"${item.title}\" and its AI summary & embeddings."
            else ->
                "This permanently deletes \"${item.title}\" (${formatTimelineFileSize(item.fileSizeBytes)}) and its transcript & embeddings."
        }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(deleteTitle) },
            text = { Text(deleteBody) },
            confirmButton = {
                TextButton(onClick = onRemoveFromTimeline) {
                    Text(
                        text = if (item.isPhoto) "Remove" else "Delete",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun ManualIndexingBar(
    totalItems: Int,
    pendingCount: Int,
    requiredModels: RequiredModelsStatus,
    indexingState: IndexingState,
    isSearching: Boolean,
    onToggleIndexing: (Boolean) -> Unit,
    onOpenModelSettings: () -> Unit,
) {
    val modelsReady = requiredModels.allReady
    val isCancelling = indexingState.isRunning && indexingState.isCancelling
    val hasError = !indexingState.isRunning &&
        indexingState.phase == IndexingPhase.ERROR &&
        !indexingState.lastError.isNullOrBlank()
    val containerColor = when {
        isCancelling -> MaterialTheme.colorScheme.secondaryContainer
        indexingState.isRunning -> MaterialTheme.colorScheme.primaryContainer
        hasError -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = when {
        isCancelling -> MaterialTheme.colorScheme.onSecondaryContainer
        indexingState.isRunning -> MaterialTheme.colorScheme.onPrimaryContainer
        hasError -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val secondaryContentColor = when {
        isCancelling -> MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
        indexingState.isRunning -> MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
        hasError -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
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
                            !modelsReady -> "AI Models Required"
                            totalItems == 0 -> "Ready to index"
                            pendingCount > 0 -> "$pendingCount of $totalItems pending indexing"
                            else -> "All $totalItems captures indexed"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = contentColor,
                    )
                    val subtitle = when {
                        isCancelling -> indexingState.currentDetail.ifBlank { "Stopping active model…" }
                        indexingState.isRunning -> indexingState.currentDetail
                        hasError -> indexingState.lastError.orEmpty()
                        !modelsReady -> "Missing in Settings: ${requiredModels.missingLabels.joinToString(", ")}."
                        else -> ""
                    }
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryContentColor,
                        )
                    }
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
                } else if (modelsReady && totalItems > 0) {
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
    savedChatsCount: Int,
    insightsCount: Int,
    onQueryChange: (String) -> Unit,
    onSelectMode: (SearchModePreference) -> Unit,
    onSubmit: () -> Unit,
    onCancelSearch: () -> Unit,
    onClear: () -> Unit,
    onOpenChatHistory: () -> Unit,
    onOpenInsights: () -> Unit,
) {
    val isTextMode = searchState.modePreference == SearchModePreference.TEXT_ONLY
    val isStandaloneMode = searchState.modePreference == SearchModePreference.STANDALONE_CHAT
    val aiBlockedByIndex = indexingRunning && !isTextMode
    val inputEnabled = !searchState.isSearching && !aiBlockedByIndex

    val predictedMode = remember(searchState.query, searchState.modePreference) {
        SearchIntentRouter.route(searchState.query, searchState.modePreference)
    }
    val isLlmMode = !isTextMode &&
        (predictedMode == ResolvedSearchMode.LLM_ANSWER || predictedMode == ResolvedSearchMode.STANDALONE_CHAT)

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
                            isTextMode -> "Filter timeline text…"
                            isStandaloneMode -> "Ask Gemma 4…"
                            else -> "Search captures or ask Mind Space…"
                        },
                    )
                },
                leadingIcon = {
                    Icon(
                        painter = painterResource(
                            if (isLlmMode) R.drawable.ic_sparkle else R.drawable.ic_search,
                        ),
                        contentDescription = null,
                        tint = when {
                            aiBlockedByIndex -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                            isLlmMode -> MaterialTheme.colorScheme.primary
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
                    onClick = onOpenInsights,
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_sparkle),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = {
                        Text(if (insightsCount > 0) "Insights ($insightsCount)" else "Insights")
                    },
                )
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

            if (searchState.isSearching) {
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
internal fun SearchProgressCancelBlock(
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StructuredAnswerCard(
    answer: StructuredMindAnswer,
    temporalLabel: String?,
    statusNote: String? = null,
    headerTitle: String = "Mind Space Answer",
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
                    text = headerTitle,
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
                        InfoBadge(
                            text = "Time: $time",
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    answer.locations.forEach { place ->
                        InfoBadge(
                            text = "Place: $place",
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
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
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                labelColor = MaterialTheme.colorScheme.onSurface,
                                leadingIconContentColor = MaterialTheme.colorScheme.primary,
                            ),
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
                                        when (item.type) {
                                            TimelineItemType.VOICE_NOTE -> R.drawable.ic_waveform
                                            TimelineItemType.PHOTO -> R.drawable.ic_photo
                                            TimelineItemType.TEXT_NOTE -> R.drawable.ic_note
                                            TimelineItemType.SCREENSHOT -> R.drawable.ic_screenshot
                                        },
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
private fun InsightsEntryBanner(
    suggestions: List<TimelineSuggestion>,
    hiddenCount: Int,
    onClick: () -> Unit,
) {
    val preview = suggestions.firstOrNull()?.title.orEmpty()
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondary,
                contentColor = MaterialTheme.colorScheme.onSecondary,
                modifier = Modifier.size(38.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_sparkle),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${suggestions.size} Mind Space Insight${if (suggestions.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                val subtitle = buildString {
                    if (preview.isNotBlank()) {
                        append(preview)
                        if (suggestions.size > 1) append(" · +${suggestions.size - 1} more")
                    } else {
                        append("Tap to review highlights from your recent captures")
                    }
                    if (hiddenCount > 0) append(" · $hiddenCount hidden")
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = "View",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimelineEntryCard(
    item: TimelineItem,
    isThisItemPlaying: Boolean,
    playbackStateFlow: StateFlow<PlaybackState>,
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
    // Only the single actively playing voice note subscribes to 25 Hz playback progress updates.
    val activePlayback = if (item.isVoiceNote && isThisItemPlaying) {
        playbackStateFlow.collectAsStateWithLifecycle().value
    } else {
        null
    }
    val isCurrent = activePlayback != null && activePlayback.noteId == item.id
    val isPlaying = isCurrent && activePlayback.isPlaying
    val progress = if (isCurrent) activePlayback.progress else 0f
    val elapsedMs = if (isCurrent) activePlayback.positionMs else 0L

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
                } else if (item.isTextNote) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(46.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(R.drawable.ic_note),
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                } else {
                    // Use a lean tonal badge here so we only decode ONE thumbnail bitmap per visual card
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(46.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(
                                    if (item.isPhoto) R.drawable.ic_photo else R.drawable.ic_screenshot,
                                ),
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }

                val formattedDate = remember(item.createdAtEpochMs) {
                    TIMELINE_FULL_DATE_FORMAT.format(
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
            } else if (item.isVisualMedia) {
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
                    InfoBadge(DateTimeHintParser.formatDisplayHint(time, item.createdAtEpochMs) ?: time)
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
                    text = formatTimelineFileSize(item.fileSizeBytes),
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
                        text = if (item.hasExternalMediaUri || item.isPhoto) "Remove" else "Delete",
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
                if (item.isVisualMedia) {
                    ScreenshotThumbnailBox(
                        item = item,
                        thumbFile = thumbFile,
                        maxEdgePx = 480,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1.05f),
                    )
                } else if (item.isTextNote) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1.05f)
                            .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f))
                            .padding(12.dp),
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_note),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = item.summary?.takeIf { it.isNotBlank() }
                                    ?: item.contentText.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 5,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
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
        mutableStateOf(
            ThumbnailLoader.getCachedBest(item.id, preferredMaxEdgePx = maxEdgePx),
        )
    }

    LaunchedEffect(item.id, thumbFile?.path, item.mediaUri, maxEdgePx) {
        if (ThumbnailLoader.getCachedThumbnail(item.id, maxEdgePx) == null) {
            ThumbnailLoader.loadThumbnail(
                context = context,
                cacheKey = item.id,
                thumbFile = thumbFile,
                mediaUri = item.mediaUri,
                maxEdgePx = maxEdgePx,
            )?.let { bitmap = it }
        }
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

private class LastDetailItemHolder(var item: TimelineItem? = null)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TimelineDetailDialog(
    item: TimelineItem?,
    playbackState: PlaybackState,
    thumbFileFor: (TimelineItem) -> File?,
    localImageFileFor: (TimelineItem) -> File? = { null },
    onDismiss: () -> Unit,
    onTogglePlay: (TimelineItem) -> Unit,
    onCopyText: (String) -> Unit,
    onScheduleFeedback: (String) -> Unit = {},
    onShare: (TimelineItem) -> Unit,
    onRename: (TimelineItem) -> Unit,
    onDelete: (TimelineItem) -> Unit,
) {
    val lastItemHolder = remember { LastDetailItemHolder() }
    if (item != null) {
        lastItemHolder.item = item
    }
    val currentItem by rememberUpdatedState(item)
    val visible = item != null

    BackHandler(enabled = visible, onBack = onDismiss)

    val effectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val spatialScaleSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val spatialOffsetSpec = MaterialTheme.motionScheme.fastSpatialSpec<IntOffset>()

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = effectsSpec),
        exit = fadeOut(animationSpec = effectsSpec),
        modifier = Modifier.fillMaxSize(),
    ) {
        val activeItem = item ?: lastItemHolder.item ?: return@AnimatedVisibility
        DisposableEffect(Unit) {
            onDispose {
                if (currentItem == null) {
                    lastItemHolder.item = null
                }
            }
        }

        val context = LocalContext.current
        val thumbFile = remember(activeItem.id, activeItem.thumbFileName, activeItem.localImageFileName) {
            thumbFileFor(activeItem)
        }
        val localImageFile = remember(activeItem.id, activeItem.localImageFileName) {
            localImageFileFor(activeItem)
        }
        var fullBitmap by remember(activeItem.id, localImageFile?.path, activeItem.mediaUri) {
            mutableStateOf(
                if (activeItem.isVisualMedia) {
                    ThumbnailLoader.getCachedBest(activeItem.id, preferredMaxEdgePx = 1800)
                } else {
                    null
                },
            )
        }
        var selectedTimeIndex by remember(activeItem.id, activeItem.signals.datesOrTimes) { mutableStateOf(0) }
        var showFullscreenImage by remember(activeItem.id) { mutableStateOf(false) }

        LaunchedEffect(visible) {
            if (!visible) {
                showFullscreenImage = false
            }
        }

        LaunchedEffect(activeItem.id, localImageFile?.path, activeItem.mediaUri) {
            if (activeItem.isVisualMedia && ThumbnailLoader.getCachedThumbnail(activeItem.id, maxEdgePx = 1800) == null) {
                ThumbnailLoader.loadFullImage(
                    context = context,
                    cacheKey = activeItem.id,
                    localImageFile = localImageFile,
                    mediaUri = activeItem.mediaUri,
                    fallbackThumbFile = thumbFile,
                )?.let { fullBitmap = it }
            }
        }

        val isCurrent = playbackState.noteId == activeItem.id
        val isPlaying = isCurrent && playbackState.isPlaying

        val scrimInteraction = remember { MutableInteractionSource() }
        val cardInteraction = remember { MutableInteractionSource() }

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.54f))
                    .clickable(
                        enabled = visible && !showFullscreenImage,
                        interactionSource = scrimInteraction,
                        indication = null,
                        onClick = onDismiss,
                    )
                    .safeDrawingPadding(),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 6.dp,
                    shadowElevation = 12.dp,
                    modifier = Modifier
                        .animateEnterExit(
                            enter = scaleIn(
                                initialScale = 0.94f,
                                animationSpec = spatialScaleSpec,
                            ) + slideInVertically(
                                animationSpec = spatialOffsetSpec,
                                initialOffsetY = { (it * 0.04f).toInt() },
                            ),
                            exit = scaleOut(
                                targetScale = 0.95f,
                                animationSpec = tween(durationMillis = 150, easing = FastOutLinearInEasing),
                            ) + slideOutVertically(
                                animationSpec = tween(durationMillis = 150, easing = FastOutLinearInEasing),
                                targetOffsetY = { (it * 0.03f).toInt() },
                            ),
                        )
                        .fillMaxWidth()
                        .padding(16.dp)
                        .heightIn(max = 720.dp)
                        .clickable(
                            interactionSource = cardInteraction,
                            indication = null,
                            onClick = {},
                        ),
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
                                    text = activeItem.title,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = TIMELINE_FULL_DATE_FORMAT.format(
                                        Instant.ofEpochMilli(activeItem.createdAtEpochMs).atZone(ZoneId.systemDefault()),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = onDismiss) {
                                Icon(painter = painterResource(R.drawable.ic_close), contentDescription = "Close")
                            }
                        }

                        if (activeItem.isVisualMedia) {
                            val bmp = fullBitmap
                            if (bmp != null) {
                                val aspect = (bmp.width.toFloat() / bmp.height.toFloat()).coerceIn(0.25f, 4f)
                                BoxWithConstraints(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 360.dp)
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                        .clickable { showFullscreenImage = true },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val boxMaxW = maxWidth
                                    val boxMaxH = if (maxHeight.isFinite) maxHeight else 360.dp
                                    val fitHeight = (boxMaxW / aspect).coerceAtMost(boxMaxH)
                                    val fitWidth = (fitHeight * aspect).coerceAtMost(boxMaxW)
                                    Image(
                                        bitmap = bmp,
                                        contentDescription = activeItem.title,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.size(width = fitWidth, height = fitHeight),
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = Color.Black.copy(alpha = 0.52f),
                                        contentColor = Color.White,
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .padding(8.dp)
                                            .size(28.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_open_in_new),
                                                contentDescription = "View full screen",
                                                modifier = Modifier.size(15.dp),
                                            )
                                        }
                                    }
                                }
                            } else {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(260.dp)
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                        .clickable { showFullscreenImage = true },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(
                                            if (activeItem.isPhoto) R.drawable.ic_photo else R.drawable.ic_screenshot,
                                        ),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(36.dp),
                                    )
                                }
                            }
                        } else if (activeItem.isVoiceNote) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            FilledTonalButton(onClick = { onTogglePlay(activeItem) }) {
                                Icon(
                                    painter = painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (isPlaying) "Pause" else "Play (${formatDuration(activeItem.durationMs)})")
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

                    if (!activeItem.summary.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = activeItem.summary,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }

                    if (!activeItem.contentText.isNullOrBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = when (activeItem.type) {
                                    TimelineItemType.VOICE_NOTE -> "Gemma 4 Transcript"
                                    TimelineItemType.TEXT_NOTE -> "Note Message"
                                    TimelineItemType.SCREENSHOT, TimelineItemType.PHOTO -> "Extracted Text & Context"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            TextButton(onClick = { onCopyText(activeItem.contentText) }) {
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
                                text = activeItem.contentText,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }

                    if (!activeItem.signals.isEmpty) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            activeItem.signals.actionItems.forEach { InfoBadge("To-Do: $it") }
                            activeItem.signals.datesOrTimes.forEach { time ->
                                val label = DateTimeHintParser.formatDisplayHint(time, activeItem.createdAtEpochMs) ?: time
                                InfoBadge("Time: $label")
                            }
                            activeItem.signals.locations.forEach { InfoBadge("Place: $it") }
                            activeItem.signals.ideas.forEach { InfoBadge("Idea: $it") }
                        }
                    }

                    // Calendar Event & Google Tasks quick scheduling when dates/times were extracted
                    if (activeItem.signals.datesOrTimes.isNotEmpty()) {
                        val activeTime = activeItem.signals.datesOrTimes.getOrElse(selectedTimeIndex) {
                            activeItem.signals.datesOrTimes.first()
                        }
                        val activeTimeDisplay = DateTimeHintParser.formatDisplayHint(activeTime, activeItem.createdAtEpochMs)
                            ?: activeTime
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Schedule ($activeTimeDisplay)",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                if (activeItem.signals.datesOrTimes.size > 1) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        activeItem.signals.datesOrTimes.forEachIndexed { idx, timeStr ->
                                            val chipLabel = DateTimeHintParser.formatDisplayHint(
                                                timeStr,
                                                activeItem.createdAtEpochMs,
                                            ) ?: timeStr
                                            FilterChip(
                                                selected = idx == selectedTimeIndex,
                                                onClick = { selectedTimeIndex = idx },
                                                colors = FilterChipDefaults.filterChipColors(
                                                    containerColor = MaterialTheme.colorScheme.surface,
                                                    labelColor = MaterialTheme.colorScheme.onSurface,
                                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                                ),
                                                label = { Text(chipLabel) },
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    FilledTonalButton(
                                        onClick = {
                                            val ok = ScheduleIntentHelper.launchCalendarEvent(
                                                context = context,
                                                title = activeItem.title,
                                                description = activeItem.summary?.takeIf { it.isNotBlank() }
                                                    ?: activeItem.contentText?.take(300),
                                                location = activeItem.signals.locations.firstOrNull(),
                                                timeHint = activeTime,
                                                referenceEpochMs = activeItem.createdAtEpochMs,
                                            )
                                            if (!ok) onScheduleFeedback("No Calendar app found")
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_calendar),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Calendar")
                                    }
                                    FilledTonalButton(
                                        onClick = {
                                            val ok = ScheduleIntentHelper.launchGoogleTask(
                                                context = context,
                                                title = activeItem.title,
                                                details = activeItem.summary?.takeIf { it.isNotBlank() }
                                                    ?: activeItem.contentText?.take(300),
                                                timeHint = activeTime,
                                                location = activeItem.signals.locations.firstOrNull(),
                                                referenceEpochMs = activeItem.createdAtEpochMs,
                                            )
                                            if (!ok) onScheduleFeedback("No Tasks app found")
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_task),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Task")
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { onShare(activeItem) }) { Text("Share") }
                            OutlinedButton(onClick = { onRename(activeItem) }) { Text("Rename") }
                        }
                        TextButton(onClick = { onDelete(activeItem) }) {
                            Text(
                                text = when {
                                    activeItem.hasExternalMediaUri -> "Remove…"
                                    activeItem.isPhoto -> "Remove"
                                    else -> "Delete"
                                },
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
            }

            if (activeItem.isVisualMedia) {
                FullscreenImageLightbox(
                    visible = showFullscreenImage,
                    item = activeItem,
                    previewBitmap = fullBitmap,
                    thumbFile = thumbFile,
                    localImageFile = localImageFile,
                    onDismiss = { showFullscreenImage = false },
                )
            }
        }
    }
}

@Composable
private fun FullscreenImageLightbox(
    visible: Boolean,
    item: TimelineItem,
    previewBitmap: ImageBitmap?,
    thumbFile: File?,
    localImageFile: File?,
    onDismiss: () -> Unit,
) {
    BackHandler(enabled = visible, onBack = onDismiss)

    val effectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val spatialScaleSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = effectsSpec),
        exit = fadeOut(animationSpec = effectsSpec),
        modifier = Modifier.fillMaxSize(),
    ) {
        val context = LocalContext.current
        var highResBitmap by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }
        var scale by remember(item.id) { mutableFloatStateOf(1f) }
        var offset by remember(item.id) { mutableStateOf(Offset.Zero) }
        var containerSize by remember { mutableStateOf(IntSize.Zero) }

        LaunchedEffect(item.id, localImageFile?.path, item.mediaUri) {
            // Decode crisp native-resolution bitmap transiently without evicting cached timeline thumbnails
            ThumbnailLoader.loadFullImage(
                context = context,
                cacheKey = null,
                localImageFile = localImageFile,
                mediaUri = item.mediaUri,
                fallbackThumbFile = thumbFile,
                maxEdgePx = 2800,
            )?.let { highResBitmap = it }
        }

        val activeBmp = highResBitmap ?: previewBitmap

        fun clampOffset(raw: Offset, targetScale: Float): Offset {
            if (targetScale <= 1f || activeBmp == null || containerSize.width <= 0 || containerSize.height <= 0) {
                return Offset.Zero
            }
            val boxW = containerSize.width.toFloat()
            val boxH = containerSize.height.toFloat()
            val imgAspect = (activeBmp.width.toFloat() / activeBmp.height.toFloat()).coerceAtLeast(0.01f)
            val fitW = if (boxW / boxH > imgAspect) boxH * imgAspect else boxW
            val fitH = if (boxW / boxH > imgAspect) boxH else boxW / imgAspect
            val maxX = ((fitW * targetScale - boxW) / 2f).coerceAtLeast(0f)
            val maxY = ((fitH * targetScale - boxH) / 2f).coerceAtLeast(0f)
            return Offset(
                x = raw.x.coerceIn(-maxX, maxX),
                y = raw.y.coerceIn(-maxY, maxY),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { containerSize = it }
                .pointerInput(item.id, activeBmp, containerSize) {
                    detectTapGestures(
                        onDoubleTap = { tap ->
                            if (scale > 1.05f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                val targetScale = 2.5f
                                val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
                                val raw = (center - tap) * (targetScale - 1f)
                                scale = targetScale
                                offset = clampOffset(raw, targetScale)
                            }
                        },
                    )
                }
                .pointerInput(item.id, activeBmp, containerSize) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val oldScale = scale
                        val newScale = (oldScale * zoom).coerceIn(1f, 5f)
                        val scaleRatio = newScale / oldScale
                        val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
                        val focalDelta = centroid - center
                        val raw = if (newScale <= 1f) {
                            Offset.Zero
                        } else {
                            (offset - focalDelta) * scaleRatio + focalDelta + pan
                        }
                        scale = newScale
                        offset = clampOffset(raw, newScale)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (activeBmp != null) {
                Image(
                    bitmap = activeBmp,
                    contentDescription = item.title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .animateEnterExit(
                            enter = scaleIn(
                                initialScale = 0.94f,
                                animationSpec = spatialScaleSpec,
                            ),
                            exit = scaleOut(
                                targetScale = 0.95f,
                                animationSpec = tween(durationMillis = 150, easing = FastOutLinearInEasing),
                            ),
                        )
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            }

            Surface(
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.58f),
                contentColor = Color.White,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(16.dp)
                    .size(44.dp),
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = "Close full-screen image",
                    )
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
private fun InfoBadge(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        contentColor = contentColor,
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

internal fun formatTimelineFileSize(bytes: Long): String {
    return when {
        bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
