package uk.usyless.usysnap.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import uk.usyless.usysnap.R
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.ai.IndexingPhase
import uk.usyless.usysnap.ai.IndexingState
import uk.usyless.usysnap.audio.PlaybackState
import uk.usyless.usysnap.data.SuggestionCategory
import uk.usyless.usysnap.data.TimelineDatabase
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
import uk.usyless.usysnap.data.TimelineSuggestion
import uk.usyless.usysnap.system.ScheduleIntentHelper
import uk.usyless.usysnap.ui.screens.TIMELINE_FULL_DATE_FORMAT
import uk.usyless.usysnap.ui.screens.TimelineDetailDialog
import uk.usyless.usysnap.ui.screens.formatTimelineFileSize
import uk.usyless.usysnap.ui.theme.UsySnapTheme
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * Full-screen Mind Space Insights Activity.
 *
 * Implemented as a dedicated [ComponentActivity] with zero custom back interception so Android 17
 * and ColorOS 17 natively drive `TYPE_CROSS_ACTIVITY` live finger-tracked predictive back progress
 * when swiping back to the Timeline or returning from [HiddenInsightsActivity].
 */
class InsightsActivity : ComponentActivity() {

    private lateinit var coordinator: MindSpaceCoordinator

    private val trashScreenshotLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        coordinator.onTrashRequestResult(result.resultCode == Activity.RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        coordinator = (application as UsySnapApp).container.mindSpaceCoordinator

        setContent {
            UsySnapTheme {
                val suggestions by coordinator.suggestions.collectAsStateWithLifecycle()
                val hiddenSuggestions by coordinator.hiddenSuggestions.collectAsStateWithLifecycle()
                val timelineItems by coordinator.timelineItems.collectAsStateWithLifecycle()
                val settings by coordinator.settings.collectAsStateWithLifecycle()
                val playbackState by coordinator.playbackState.collectAsStateWithLifecycle()
                val indexingState by coordinator.indexingState.collectAsStateWithLifecycle()
                val searchState by coordinator.searchState.collectAsStateWithLifecycle()

                val itemsById = remember(timelineItems) { timelineItems.associateBy { it.id } }
                val hasGemma = remember(settings.gemmaModelPath) {
                    settings.gemmaModelPath?.let { File(it).exists() } == true
                }
                val hasIndexedItems = remember(timelineItems) {
                    timelineItems.any { !it.contentText.isNullOrBlank() }
                }
                val snackbarHostState = remember { SnackbarHostState() }
                val lifecycleOwner = LocalLifecycleOwner.current

                var selectedDetailItem by remember { mutableStateOf<TimelineItem?>(null) }
                var itemToRename by remember { mutableStateOf<TimelineItem?>(null) }
                var itemToDelete by remember { mutableStateOf<TimelineItem?>(null) }

                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        coordinator.messages.collect { message ->
                            snackbarHostState.showSnackbar(message)
                        }
                    }
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                    ) {
                        InsightsScreenContent(
                            suggestions = suggestions,
                            hiddenCount = hiddenSuggestions.size,
                            itemsById = itemsById,
                            hasGemma = hasGemma,
                            hasIndexedItems = hasIndexedItems,
                            indexingState = indexingState,
                            isSearching = searchState.isSearching,
                            onBack = { finish() },
                            onRefreshInsights = { coordinator.toggleIndexingOrInsights(forceSuggestionsRefresh = true) },
                            onStopIndexing = { coordinator.toggleIndexingOrInsights(forceSuggestionsRefresh = false) },
                            onOpenHiddenInsights = {
                                startActivity(Intent(this@InsightsActivity, HiddenInsightsActivity::class.java))
                            },
                            onHideSuggestion = coordinator::dismissSuggestion,
                            onOpenSourceItem = { selectedDetailItem = it },
                            onScheduleFeedback = coordinator::showMessage,
                        )
                    }
                }

                InsightSourceDialogsHost(
                    timelineItems = timelineItems,
                    playbackState = playbackState,
                    coordinator = coordinator,
                    selectedDetailItem = selectedDetailItem,
                    itemToRename = itemToRename,
                    itemToDelete = itemToDelete,
                    onDismissDetail = { selectedDetailItem = null },
                    onStartRename = {
                        selectedDetailItem = null
                        itemToRename = it
                    },
                    onDismissRename = { itemToRename = null },
                    onStartDelete = {
                        selectedDetailItem = null
                        itemToDelete = it
                    },
                    onDismissDelete = { itemToDelete = null },
                    onLaunchTrashRequest = { request -> trashScreenshotLauncher.launch(request) },
                )
            }
        }
    }
}

@Composable
private fun InsightsScreenContent(
    suggestions: List<TimelineSuggestion>,
    hiddenCount: Int,
    itemsById: Map<String, TimelineItem>,
    hasGemma: Boolean,
    hasIndexedItems: Boolean,
    indexingState: IndexingState,
    isSearching: Boolean,
    onBack: () -> Unit,
    onRefreshInsights: () -> Unit,
    onStopIndexing: () -> Unit,
    onOpenHiddenInsights: () -> Unit,
    onHideSuggestion: (String) -> Unit,
    onOpenSourceItem: (TimelineItem) -> Unit,
    onScheduleFeedback: (String) -> Unit,
) {
    val navBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val canRefresh = hasGemma && hasIndexedItems && !indexingState.isRunning && !isSearching

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        painter = painterResource(R.drawable.ic_arrow_back),
                        contentDescription = "Back",
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Insights",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "${suggestions.size} active insight${if (suggestions.size == 1) "" else "s"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = onRefreshInsights,
                    enabled = canRefresh,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_refresh),
                        contentDescription = "Refresh insights",
                    )
                }
                FilledTonalButton(
                    onClick = onOpenHiddenInsights,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_visibility_off),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(if (hiddenCount > 0) "Hidden ($hiddenCount)" else "Hidden")
                }
            }
        }

        if (indexingState.isRunning) {
            val isCancelling = indexingState.isCancelling
            Surface(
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
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .clip(RoundedCornerShape(20.dp)),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isCancelling) "Cancelling…" else indexingState.phase.label,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            if (indexingState.currentDetail.isNotBlank()) {
                                Text(
                                    text = indexingState.currentDetail,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        if (isCancelling) {
                            FilledTonalButton(onClick = {}, enabled = false) {
                                Text("Stopping…")
                            }
                        } else {
                            Button(
                                onClick = onStopIndexing,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                            ) {
                                Text("Stop")
                            }
                        }
                    }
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
        } else if (indexingState.phase == IndexingPhase.ERROR && !indexingState.lastError.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(
                    text = indexingState.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        if (suggestions.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 28.dp)
                    .padding(bottom = navBottomPadding),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_sparkle),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(42.dp),
                    )
                    Text(
                        text = if (hiddenCount > 0) "All caught up" else "No active insights yet",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = when {
                            !hasGemma -> "Add Gemma 4 E4B in Settings and index your captures to generate Mind Space insights."
                            !hasIndexedItems -> "Index your voice notes, screenshots, photos, or text notes from the Timeline first."
                            hiddenCount > 0 -> "Every recent highlight has been hidden. Hidden insights stay suppressed for ${TimelineDatabase.SUGGESTION_RETENTION_DAYS} days so they won't reappear on future runs."
                            else -> "Tap Refresh to scan your recent captures from the last 14 days for tasks, upcoming events, places, and ideas."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        if (hasGemma && hasIndexedItems) {
                            FilledTonalButton(
                                onClick = onRefreshInsights,
                                enabled = canRefresh,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_sparkle),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Refresh Insights")
                            }
                        }
                        if (hiddenCount > 0) {
                            OutlinedButton(onClick = onOpenHiddenInsights) {
                                Text("View Hidden ($hiddenCount)")
                            }
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 14.dp,
                    bottom = navBottomPadding + 16.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(suggestions, key = { it.id }, contentType = { "active_insight" }) { suggestion ->
                    InsightFullCard(
                        suggestion = suggestion,
                        itemsById = itemsById,
                        isHiddenView = false,
                        onHide = { onHideSuggestion(suggestion.id) },
                        onRestore = null,
                        onDeletePermanently = null,
                        onOpenSourceItem = onOpenSourceItem,
                        onScheduleFeedback = onScheduleFeedback,
                    )
                }

                item(key = "retention_footer", contentType = "footer") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    ) {
                        Text(
                            text = "Generated from up to 12 indexed captures in the last 14 days (up to 5 active). " +
                                "Hiding an insight suppresses it on future runs for ${TimelineDatabase.SUGGESTION_RETENTION_DAYS} days (max ${TimelineDatabase.MAX_HIDDEN_SUGGESTIONS} hidden).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InsightFullCard(
    suggestion: TimelineSuggestion,
    itemsById: Map<String, TimelineItem>,
    isHiddenView: Boolean,
    onHide: (() -> Unit)?,
    onRestore: (() -> Unit)?,
    onDeletePermanently: (() -> Unit)?,
    onOpenSourceItem: (TimelineItem) -> Unit,
    onScheduleFeedback: (String) -> Unit,
) {
    val context = LocalContext.current
    val resolvedSources = remember(suggestion.sourceItemIds, itemsById) {
        suggestion.sourceItemIds.mapNotNull { itemsById[it] }
    }
    val primarySource = resolvedSources.firstOrNull()

    val cardBg = if (isHiddenView) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        when (suggestion.category) {
            SuggestionCategory.ACTION_ITEM -> MaterialTheme.colorScheme.primaryContainer
            SuggestionCategory.UPCOMING -> MaterialTheme.colorScheme.tertiaryContainer
            SuggestionCategory.LOCATION -> MaterialTheme.colorScheme.secondaryContainer
            SuggestionCategory.IDEA, SuggestionCategory.NOTE -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
    }
    val cardFg = if (isHiddenView) {
        MaterialTheme.colorScheme.onSurface
    } else {
        when (suggestion.category) {
            SuggestionCategory.ACTION_ITEM -> MaterialTheme.colorScheme.onPrimaryContainer
            SuggestionCategory.UPCOMING -> MaterialTheme.colorScheme.onTertiaryContainer
            SuggestionCategory.LOCATION -> MaterialTheme.colorScheme.onSecondaryContainer
            SuggestionCategory.IDEA, SuggestionCategory.NOTE -> MaterialTheme.colorScheme.onSurface
        }
    }
    val badgeBg = if (isHiddenView) {
        MaterialTheme.colorScheme.surfaceContainerHighest
    } else {
        when (suggestion.category) {
            SuggestionCategory.ACTION_ITEM -> MaterialTheme.colorScheme.primary
            SuggestionCategory.UPCOMING -> MaterialTheme.colorScheme.tertiary
            SuggestionCategory.LOCATION -> MaterialTheme.colorScheme.secondary
            SuggestionCategory.IDEA, SuggestionCategory.NOTE -> MaterialTheme.colorScheme.surfaceContainerHighest
        }
    }
    val badgeFg = if (isHiddenView) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        when (suggestion.category) {
            SuggestionCategory.ACTION_ITEM -> MaterialTheme.colorScheme.onPrimary
            SuggestionCategory.UPCOMING -> MaterialTheme.colorScheme.onTertiary
            SuggestionCategory.LOCATION -> MaterialTheme.colorScheme.onSecondary
            SuggestionCategory.IDEA, SuggestionCategory.NOTE -> MaterialTheme.colorScheme.onSurface
        }
    }

    val timestampText = remember(suggestion.createdAtEpochMs, suggestion.dismissedAtEpochMs, isHiddenView) {
        val ts = if (isHiddenView && (suggestion.dismissedAtEpochMs ?: 0L) > 0L) {
            suggestion.dismissedAtEpochMs!!
        } else {
            suggestion.createdAtEpochMs
        }
        val formatted = TIMELINE_FULL_DATE_FORMAT.format(
            Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()),
        )
        if (isHiddenView) "Hidden · $formatted" else "Generated · $formatted"
    }

    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = cardBg,
            contentColor = cardFg,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .clickable(enabled = primarySource != null) {
                primarySource?.let(onOpenSourceItem)
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                    Text(
                        text = timestampText,
                        style = MaterialTheme.typography.labelSmall,
                        color = cardFg.copy(alpha = 0.72f),
                    )
                }

                if (!isHiddenView && onHide != null) {
                    IconButton(
                        onClick = onHide,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_visibility_off),
                            contentDescription = "Hide insight",
                            tint = cardFg,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Text(
                text = suggestion.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )

            Text(
                text = suggestion.detail,
                style = MaterialTheme.typography.bodyMedium,
            )

            if (!suggestion.timeHint.isNullOrBlank() || !suggestion.locationHint.isNullOrBlank()) {
                val hintLine = listOfNotNull(
                    suggestion.timeHint?.let { "When: $it" },
                    suggestion.locationHint?.let { "Where: $it" },
                ).joinToString(" · ")
                Text(
                    text = hintLine,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = cardFg.copy(alpha = 0.85f),
                )
            }

            if (resolvedSources.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    resolvedSources.forEach { source ->
                        AssistChip(
                            onClick = { onOpenSourceItem(source) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(
                                        when (source.type) {
                                            TimelineItemType.VOICE_NOTE -> R.drawable.ic_waveform
                                            TimelineItemType.PHOTO -> R.drawable.ic_photo
                                            TimelineItemType.TEXT_NOTE -> R.drawable.ic_note
                                            TimelineItemType.SCREENSHOT -> R.drawable.ic_screenshot
                                        },
                                    ),
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                            },
                            label = {
                                Text(
                                    text = source.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }
            }

            val isTimed = !isHiddenView &&
                (!suggestion.timeHint.isNullOrBlank() || suggestion.category == SuggestionCategory.UPCOMING)
            if (isTimed) {
                val refMs = primarySource?.createdAtEpochMs ?: suggestion.createdAtEpochMs
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = badgeBg.copy(alpha = 0.16f),
                        contentColor = cardFg,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(50))
                            .clickable {
                                val ok = ScheduleIntentHelper.launchCalendarEvent(
                                    context = context,
                                    title = suggestion.title,
                                    description = suggestion.detail,
                                    location = suggestion.locationHint,
                                    timeHint = suggestion.timeHint,
                                    referenceEpochMs = refMs,
                                )
                                if (!ok) onScheduleFeedback("No Calendar app found")
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_calendar),
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = "Calendar",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = badgeBg.copy(alpha = 0.16f),
                        contentColor = cardFg,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(50))
                            .clickable {
                                val ok = ScheduleIntentHelper.launchGoogleTask(
                                    context = context,
                                    title = suggestion.title,
                                    details = suggestion.detail,
                                    timeHint = suggestion.timeHint,
                                    location = suggestion.locationHint,
                                )
                                if (!ok) onScheduleFeedback("No Tasks app found")
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_task),
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = "Task",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            if (isHiddenView) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onRestore != null) {
                        FilledTonalButton(
                            onClick = onRestore,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_restore),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Restore")
                        }
                    }
                    if (onDeletePermanently != null) {
                        TextButton(onClick = onDeletePermanently) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Delete", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun InsightSourceDialogsHost(
    timelineItems: List<TimelineItem>,
    playbackState: PlaybackState,
    coordinator: MindSpaceCoordinator,
    selectedDetailItem: TimelineItem?,
    itemToRename: TimelineItem?,
    itemToDelete: TimelineItem?,
    onDismissDetail: () -> Unit,
    onStartRename: (TimelineItem) -> Unit,
    onDismissRename: () -> Unit,
    onStartDelete: (TimelineItem) -> Unit,
    onDismissDelete: () -> Unit,
    onLaunchTrashRequest: (IntentSenderRequest) -> Unit,
) {
    val context = LocalContext.current

    selectedDetailItem?.let { detail ->
        val latest = timelineItems.find { it.id == detail.id } ?: detail
        TimelineDetailDialog(
            item = latest,
            playbackState = playbackState,
            thumbFile = coordinator.thumbFileFor(latest),
            localImageFile = coordinator.localImageFileFor(latest),
            onDismiss = onDismissDetail,
            onTogglePlay = { coordinator.togglePlay(latest) },
            onSeek = { coordinator.seekPlay(latest, it) },
            onCopyText = { text ->
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("UsySnap text", text))
                coordinator.showMessage("Copied text")
            },
            onScheduleFeedback = coordinator::showMessage,
            onShare = {
                coordinator.buildShareIntent(latest)?.let { share ->
                    try {
                        context.startActivity(Intent.createChooser(share, "Share capture"))
                    } catch (_: Exception) {}
                }
            },
            onRename = { onStartRename(latest) },
            onDelete = { onStartDelete(latest) },
        )
    }

    itemToRename?.let { target ->
        var text by remember(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = onDismissRename,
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
                        coordinator.renameItem(target, text)
                        onDismissRename()
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = onDismissRename) { Text("Cancel") }
            },
        )
    }

    itemToDelete?.let { target ->
        if (target.hasExternalMediaUri) {
            AlertDialog(
                onDismissRequest = onDismissDelete,
                title = { Text("Remove screenshot?") },
                text = {
                    Text("You can remove \"${target.title}\" from UsySnap's timeline while keeping the original image in Gallery, or move the actual screenshot file to the system Recycling Bin.")
                },
                confirmButton = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(
                            onClick = {
                                coordinator.removeItemFromTimeline(target)
                                onDismissDelete()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Remove from Timeline (Keep File)")
                        }
                        Button(
                            onClick = {
                                coordinator.prepareTrashScreenshotsRequest(listOf(target))
                                    ?.let(onLaunchTrashRequest)
                                onDismissDelete()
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
                    TextButton(onClick = onDismissDelete) { Text("Cancel") }
                },
            )
        } else {
            val deleteTitle = when {
                target.isScreenshot -> "Delete screenshot?"
                target.isPhoto -> "Remove imported photo?"
                target.isTextNote -> "Delete text note?"
                else -> "Delete voice note?"
            }
            val deleteBody = when {
                target.isScreenshot ->
                    "This permanently deletes \"${target.title}\" (${formatTimelineFileSize(target.fileSizeBytes)}) and its AI summary & embeddings from UsySnap."
                target.isPhoto ->
                    "This removes \"${target.title}\" and its AI index from UsySnap. Your original photo in Gallery is untouched."
                target.isTextNote ->
                    "This permanently deletes \"${target.title}\" and its AI summary & embeddings."
                else ->
                    "This permanently deletes \"${target.title}\" (${formatTimelineFileSize(target.fileSizeBytes)}) and its transcript & embeddings."
            }
            AlertDialog(
                onDismissRequest = onDismissDelete,
                title = { Text(deleteTitle) },
                text = { Text(deleteBody) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            coordinator.removeItemFromTimeline(target)
                            onDismissDelete()
                        },
                    ) {
                        Text(
                            text = if (target.isPhoto) "Remove" else "Delete",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissDelete) { Text("Cancel") }
                },
            )
        }
    }
}
