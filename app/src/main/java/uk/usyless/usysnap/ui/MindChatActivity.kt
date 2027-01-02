package uk.usyless.usysnap.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import uk.usyless.usysnap.R
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.ai.LoadedModelKind
import uk.usyless.usysnap.ai.ModelRuntimeStatus
import uk.usyless.usysnap.ai.SearchModePreference
import uk.usyless.usysnap.ai.StructuredMindAnswer
import uk.usyless.usysnap.data.ActiveChatSession
import uk.usyless.usysnap.data.ChatTurn
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.ui.screens.SearchProgressCancelBlock
import uk.usyless.usysnap.ui.screens.StructuredAnswerCard
import uk.usyless.usysnap.ui.screens.TimelineDetailDialog
import uk.usyless.usysnap.ui.screens.formatTimelineFileSize
import uk.usyless.usysnap.ui.theme.UsySnapTheme

/**
 * Full-screen Mind Space Chat Activity.
 *
 * Hosted as a dedicated [ComponentActivity] so ColorOS 17 and Android 17 natively animate
 * `TYPE_CROSS_ACTIVITY` live finger-tracked predictive back progress when swiping back to the
 * Timeline (and when swiping back from [SavedChatsActivity] to this chat).
 */
class MindChatActivity : ComponentActivity() {

    private lateinit var coordinator: MindSpaceCoordinator
    private var displayedSessionId: String? = null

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
                val activeChat by coordinator.activeChat.collectAsStateWithLifecycle()
                val timelineItems by coordinator.timelineItems.collectAsStateWithLifecycle()
                val playbackState by coordinator.playbackState.collectAsStateWithLifecycle()
                val indexingState by coordinator.indexingState.collectAsStateWithLifecycle()
                val runtimeStatus by coordinator.modelRuntimeStatus.collectAsStateWithLifecycle()
                val searchState by coordinator.searchState.collectAsStateWithLifecycle()

                val itemsById = remember(timelineItems) { timelineItems.associateBy { it.id } }
                val snackbarHostState = remember { SnackbarHostState() }
                val lifecycleOwner = LocalLifecycleOwner.current
                val focusManager = LocalFocusManager.current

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

                LaunchedEffect(timelineItems, selectedDetailItem) {
                    val currentDetail = selectedDetailItem
                    if (currentDetail != null && timelineItems.none { it.id == currentDetail.id }) {
                        selectedDetailItem = null
                    }
                }

                LaunchedEffect(activeChat?.id) {
                    activeChat?.id?.let { displayedSessionId = it }
                }

                // Finish cleanly if restored after process death with no active chat session
                LaunchedEffect(activeChat, searchState.isSearching) {
                    if ((activeChat == null || activeChat?.turns.isNullOrEmpty()) && !searchState.isSearching) {
                        finish()
                    }
                }

                // Only block back while an LLM turn is actively generating; otherwise leave back
                // completely unhandled so ColorOS 17 runs native TYPE_CROSS_ACTIVITY predictive back.
                BackHandler(enabled = searchState.isSearching) {
                    // User can explicitly tap Stop to cancel a running query
                }

                Box(modifier = Modifier.fillMaxSize()) {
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
                            val session = activeChat
                            if (session != null && session.turns.isNotEmpty()) {
                                MindChatScreenContent(
                                    session = session,
                                    itemsById = itemsById,
                                    runtimeStatus = runtimeStatus,
                                    indexingRunning = indexingState.isRunning,
                                    isSearching = searchState.isSearching,
                                    isCancelling = searchState.isCancelling,
                                    progressMessage = searchState.progressMessage,
                                    pendingUserQuery = searchState.pendingUserQuery,
                                    onToggleSave = coordinator::toggleSaveActiveChat,
                                    onOpenHistory = {
                                        startActivity(Intent(this@MindChatActivity, SavedChatsActivity::class.java))
                                    },
                                    onCloseChat = { finish() },
                                    onUnloadWarmModels = coordinator::unloadWarmModels,
                                    onSendFollowUp = { followUp ->
                                        focusManager.clearFocus()
                                        coordinator.submitSearch(
                                            explicitQuery = followUp,
                                            explicitMode = if (session.isStandalone) {
                                                SearchModePreference.STANDALONE_CHAT
                                            } else {
                                                SearchModePreference.ASK_LLM
                                            },
                                            continueActiveChat = true,
                                        )
                                    },
                                    onCancelSearch = coordinator::cancelSearch,
                                    onOpenItem = { selectedDetailItem = it },
                                )
                            }
                        }
                    }

                    // Cited capture detail overlay (same Android Window -> zero window flash)
                    val activeDetailItem = selectedDetailItem?.let { detail ->
                        timelineItems.find { it.id == detail.id } ?: detail
                    }
                    TimelineDetailDialog(
                        item = activeDetailItem,
                        playbackState = playbackState,
                        thumbFileFor = coordinator::thumbFileFor,
                        localImageFileFor = coordinator::localImageFileFor,
                        onDismiss = { selectedDetailItem = null },
                        onTogglePlay = coordinator::togglePlay,
                        onCopyText = { text ->
                            val cm = getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("UsySnap text", text))
                            coordinator.showMessage("Copied text")
                        },
                        onScheduleFeedback = coordinator::showMessage,
                        onShare = { target ->
                            coordinator.buildShareIntent(target)?.let { share ->
                                try {
                                    startActivity(Intent.createChooser(share, "Share capture"))
                                } catch (_: Exception) {
                                }
                            }
                        },
                        onRename = { target ->
                            itemToRename = target
                        },
                        onDelete = { target ->
                            itemToDelete = target
                        },
                    )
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
                                    coordinator.renameItem(target, text)
                                    itemToRename = null
                                },
                            ) { Text("Save") }
                        },
                        dismissButton = {
                            TextButton(onClick = { itemToRename = null }) { Text("Cancel") }
                        },
                    )
                }

                // Delete / Remove dialog
                itemToDelete?.let { target ->
                    if (target.hasExternalMediaUri) {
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
                                            coordinator.removeItemFromTimeline(target)
                                            if (selectedDetailItem?.id == target.id) {
                                                selectedDetailItem = null
                                            }
                                            itemToDelete = null
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("Remove from Timeline (Keep File)")
                                    }
                                    Button(
                                        onClick = {
                                            val request = coordinator.prepareTrashScreenshotsRequest(listOf(target))
                                            if (request != null) {
                                                trashScreenshotLauncher.launch(request)
                                            }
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
                            onDismissRequest = { itemToDelete = null },
                            title = { Text(deleteTitle) },
                            text = { Text(deleteBody) },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        coordinator.removeItemFromTimeline(target)
                                        if (selectedDetailItem?.id == target.id) {
                                            selectedDetailItem = null
                                        }
                                        itemToDelete = null
                                    },
                                ) {
                                    Text(
                                        text = if (target.isPhoto) "Remove" else "Delete",
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { itemToDelete = null }) { Text("Cancel") }
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            coordinator.clearActiveChat(expectedSessionId = displayedSessionId)
        }
        super.onDestroy()
    }
}

@Composable
private fun MindChatScreenContent(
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

    val lastAnchorIndex = session.turns.size +
        (if (isSearching) 1 else 0) +
        (if (session.isContextFull) 1 else 0)

    LaunchedEffect(session.id, session.turns.size, isSearching, isCancelling, session.isContextFull) {
        chatListState.animateScrollToItem(lastAnchorIndex)
    }

    LaunchedEffect(imeBottomPx, lastAnchorIndex) {
        if (imeBottomPx > 0) {
            chatListState.scrollToItem(lastAnchorIndex)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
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
                    .statusBarsPadding()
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
                                text = if (session.isStandalone) "Gemma Chat" else "Mind Space Chat",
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
                                    if (session.isStandalone) {
                                        append("Standalone · ")
                                    }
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
            }
        }

        // Scrollable conversation thread (auto-snaps to bottom)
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
                    isStandalone = session.isStandalone,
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
                                text = "Save this chat or start a new one to continue.",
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

            item(key = "chat_bottom_anchor", contentType = "spacer") {
                Spacer(modifier = Modifier.height(1.dp))
            }
        }

        // Docked Bottom Follow-Up Composer (cleanly covers nav bar when idle and rises with keyboard)
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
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
                        isStandalone = session.isStandalone,
                        isSearching = isSearching,
                        indexingRunning = indexingRunning,
                        onSendFollowUp = onSendFollowUp,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatTurnBlock(
    turn: ChatTurn,
    isStandalone: Boolean,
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

        StructuredAnswerCard(
            answer = structured,
            temporalLabel = turn.temporalLabel,
            statusNote = turn.statusNote,
            headerTitle = if (isStandalone) "Gemma 4" else "Mind Space Answer",
            onOpenItem = onOpenItem,
        )
    }
}

@Composable
private fun ChatFollowUpComposer(
    isStandalone: Boolean,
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
                        isStandalone -> "Message Gemma 4…"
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
            Text(if (isStandalone) "Send" else "Ask")
        }
    }
}
