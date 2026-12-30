package uk.usyless.usysnap.ui

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import uk.usyless.usysnap.R
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.data.TimelineDatabase
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineSuggestion
import uk.usyless.usysnap.ui.theme.UsySnapTheme

/**
 * Full-screen Hidden Insights Activity.
 *
 * Displays insights the user dismissed from [InsightsActivity]. Keeping them here prevents
 * Gemma 4 from re-suggesting them on subsequent Insights runs for 30 days (capped at 50 items),
 * while allowing one-tap restore or permanent deletion.
 *
 * Hosted as a dedicated [ComponentActivity] with zero custom back interception so ColorOS 17 and
 * Android 17 natively animate `TYPE_CROSS_ACTIVITY` live finger-tracked predictive back progress.
 */
class HiddenInsightsActivity : ComponentActivity() {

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
                val hiddenSuggestions by coordinator.hiddenSuggestions.collectAsStateWithLifecycle()
                val timelineItems by coordinator.timelineItems.collectAsStateWithLifecycle()
                val playbackState by coordinator.playbackState.collectAsStateWithLifecycle()

                val itemsById = remember(timelineItems) { timelineItems.associateBy { it.id } }
                val snackbarHostState = remember { SnackbarHostState() }
                val lifecycleOwner = LocalLifecycleOwner.current

                var selectedDetailItem by remember { mutableStateOf<TimelineItem?>(null) }
                var itemToRename by remember { mutableStateOf<TimelineItem?>(null) }
                var itemToDelete by remember { mutableStateOf<TimelineItem?>(null) }
                var confirmClearAll by remember { mutableStateOf(false) }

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
                        HiddenInsightsScreenContent(
                            hiddenSuggestions = hiddenSuggestions,
                            itemsById = itemsById,
                            onBack = { finish() },
                            onRequestClearAll = { confirmClearAll = true },
                            onRestore = coordinator::restoreSuggestion,
                            onDeletePermanently = coordinator::deleteSuggestion,
                            onOpenSourceItem = { selectedDetailItem = it },
                            onScheduleFeedback = coordinator::showMessage,
                        )
                    }
                }

                if (confirmClearAll) {
                    AlertDialog(
                        onDismissRequest = { confirmClearAll = false },
                        title = { Text("Clear all hidden insights?") },
                        text = {
                            Text(
                                "This removes all ${hiddenSuggestions.size} hidden insight(s). " +
                                    "Topics from captures within the last 14 days may reappear the next time Insights runs.",
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    coordinator.clearHiddenSuggestions()
                                    confirmClearAll = false
                                },
                            ) {
                                Text("Clear All", color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { confirmClearAll = false }) { Text("Cancel") }
                        },
                    )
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
private fun HiddenInsightsScreenContent(
    hiddenSuggestions: List<TimelineSuggestion>,
    itemsById: Map<String, TimelineItem>,
    onBack: () -> Unit,
    onRequestClearAll: () -> Unit,
    onRestore: (String) -> Unit,
    onDeletePermanently: (String) -> Unit,
    onOpenSourceItem: (TimelineItem) -> Unit,
    onScheduleFeedback: (String) -> Unit,
) {
    val navBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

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
                        text = "Hidden Insights",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "${hiddenSuggestions.size} hidden · kept ${TimelineDatabase.SUGGESTION_RETENTION_DAYS} days (max ${TimelineDatabase.MAX_HIDDEN_SUGGESTIONS})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (hiddenSuggestions.isNotEmpty()) {
                    TextButton(onClick = onRequestClearAll) {
                        Text("Clear All", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        if (hiddenSuggestions.isEmpty()) {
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
                        painter = painterResource(R.drawable.ic_visibility_off),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(40.dp),
                    )
                    Text(
                        text = "No hidden insights",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "When you hide an insight, it moves here and stays suppressed across future Insights runs for ${TimelineDatabase.SUGGESTION_RETENTION_DAYS} days (capped at ${TimelineDatabase.MAX_HIDDEN_SUGGESTIONS} entries).",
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
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 14.dp,
                    bottom = navBottomPadding + 16.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(hiddenSuggestions, key = { it.id }, contentType = { "hidden_insight" }) { suggestion ->
                    InsightFullCard(
                        suggestion = suggestion,
                        itemsById = itemsById,
                        isHiddenView = true,
                        onHide = null,
                        onRestore = { onRestore(suggestion.id) },
                        onDeletePermanently = { onDeletePermanently(suggestion.id) },
                        onOpenSourceItem = onOpenSourceItem,
                        onScheduleFeedback = onScheduleFeedback,
                    )
                }

                item(key = "hidden_info_footer", contentType = "footer") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    ) {
                        Text(
                            text = "Hidden insights are automatically pruned after ${TimelineDatabase.SUGGESTION_RETENTION_DAYS} days or once more than ${TimelineDatabase.MAX_HIDDEN_SUGGESTIONS} are stored. Deleting an entry allows Gemma 4 to suggest it again if its capture is still in the 14-day window.",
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
