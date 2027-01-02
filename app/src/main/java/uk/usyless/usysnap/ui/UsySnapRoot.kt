package uk.usyless.usysnap.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import uk.usyless.usysnap.R
import uk.usyless.usysnap.ai.ModelSlot
import uk.usyless.usysnap.audio.PlaybackState
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.countUnindexedItems
import uk.usyless.usysnap.ui.screens.DeleteTimelineItemDialog
import uk.usyless.usysnap.ui.screens.HomeScreen
import uk.usyless.usysnap.ui.screens.RenameTimelineItemDialog
import uk.usyless.usysnap.ui.screens.TimelineDetailDialog
import uk.usyless.usysnap.ui.screens.TimelineScreen
import uk.usyless.usysnap.ui.screens.SettingsScreen
import kotlinx.coroutines.flow.StateFlow
import java.io.File

private enum class AppTab(val label: String, val iconRes: Int) {
    HOME("Snap Key", R.drawable.ic_home),
    TIMELINE("Timeline", R.drawable.ic_sparkle),
    SETTINGS("Settings", R.drawable.ic_tune),
}

@Composable
fun UsySnapRoot(
    viewModel: MainViewModel,
    onRequestAudioPermission: () -> Unit,
    onRequestPhotosPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onPickModelFile: (ModelSlot) -> Unit,
    onPickGalleryPhotos: () -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onRequestTrashScreenshots: (List<TimelineItem>) -> Unit,
    onOpenSavedChats: () -> Unit,
    onOpenInsights: () -> Unit,
) {
    var activeTab by rememberSaveable {
        mutableStateOf(
            if (viewModel.setupStatus.value.isCoreReady) AppTab.TIMELINE else AppTab.HOME,
        )
    }
    var selectedDetailItem by remember { mutableStateOf<TimelineItem?>(null) }
    var itemToRename by remember { mutableStateOf<TimelineItem?>(null) }
    var itemToDelete by remember { mutableStateOf<TimelineItem?>(null) }

    val context = LocalContext.current
    val saveableStateHolder = rememberSaveableStateHolder()
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val setupStatus by viewModel.setupStatus.collectAsStateWithLifecycle()
    val listenerStatus by viewModel.listenerStatus.collectAsStateWithLifecycle()
    val recordingState by viewModel.recordingState.collectAsStateWithLifecycle()
    val timelineItems by viewModel.timelineItems.collectAsStateWithLifecycle()
    val hasLoadedTimeline by viewModel.hasLoadedTimeline.collectAsStateWithLifecycle()
    val timelineFilter by viewModel.timelineFilter.collectAsStateWithLifecycle()
    val galleryGridMode by viewModel.galleryGridMode.collectAsStateWithLifecycle()
    val timelineDisplayState by viewModel.timelineDisplayState.collectAsStateWithLifecycle()
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val hiddenSuggestions by viewModel.hiddenSuggestions.collectAsStateWithLifecycle()
    val indexingState by viewModel.indexingState.collectAsStateWithLifecycle()
    val runtimeStatus by viewModel.modelRuntimeStatus.collectAsStateWithLifecycle()
    val searchState by viewModel.searchState.collectAsStateWithLifecycle()
    val savedChats by viewModel.savedChats.collectAsStateWithLifecycle()
    val modelImportState by viewModel.modelImportState.collectAsStateWithLifecycle()
    val backupTransferState by viewModel.backupTransferState.collectAsStateWithLifecycle()
    val gemmaModelInfo by viewModel.gemmaModelInfo.collectAsStateWithLifecycle()
    val embeddingModelInfo by viewModel.embeddingModelInfo.collectAsStateWithLifecycle()
    val parakeetModelInfo by viewModel.parakeetModelInfo.collectAsStateWithLifecycle()
    val availableModelFiles by viewModel.availableModelFiles.collectAsStateWithLifecycle()
    val hardwareCapabilities by viewModel.hardwareCapabilities.collectAsStateWithLifecycle()

    val unindexedCount = remember(
        timelineItems,
        settings.gemmaModelPath,
        settings.gemmaModelSignature,
        settings.embeddingModelPath,
        settings.embeddingModelSignature,
        settings.parakeetModelPath,
        settings.parakeetModelSignature,
    ) {
        countUnindexedItems(timelineItems, settings)
    }

    LaunchedEffect(timelineItems, selectedDetailItem) {
        val currentDetail = selectedDetailItem
        if (currentDetail != null && timelineItems.none { it.id == currentDetail.id }) {
            selectedDetailItem = null
        }
    }

    LaunchedEffect(activeTab) {
        viewModel.setSettingsTabVisible(activeTab == AppTab.SETTINGS)
    }

    val pendingOpenTimelineTab by viewModel.pendingOpenTimelineTab.collectAsStateWithLifecycle()
    LaunchedEffect(pendingOpenTimelineTab) {
        if (pendingOpenTimelineTab) {
            activeTab = AppTab.TIMELINE
            viewModel.consumeOpenTimelineTab()
        }
    }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.messages.collect { message ->
                snackbarHostState.showSnackbar(message)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                NavigationBar {
                    AppTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = activeTab == tab,
                            onClick = { activeTab = tab },
                            icon = {
                                BadgedBox(
                                    badge = {
                                        when {
                                            tab == AppTab.HOME && !setupStatus.isCoreReady -> Badge()
                                            tab == AppTab.TIMELINE && unindexedCount > 0 -> {
                                                Badge {
                                                    Text(if (unindexedCount > 99) "99+" else unindexedCount.toString())
                                                }
                                            }
                                        }
                                    },
                                ) {
                                    Icon(
                                        painter = painterResource(tab.iconRes),
                                        contentDescription = tab.label,
                                    )
                                }
                            },
                            label = { Text(tab.label) },
                        )
                    }
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
            ) {
                saveableStateHolder.SaveableStateProvider(key = activeTab) {
                    when (activeTab) {
                        AppTab.HOME -> HomeScreen(
                            settings = settings,
                            setupStatus = setupStatus,
                            listenerStatus = listenerStatus,
                            recordingState = recordingState,
                            onStartListener = viewModel::startListener,
                            onStopListener = viewModel::stopListener,
                            onRestartListener = viewModel::restartListener,
                            onStopActiveRecording = viewModel::stopActiveRecording,
                            onTestScreenshot = viewModel::testScreenshot,
                            onStartTestRecording = viewModel::startTestRecording,
                            onStopTestRecording = viewModel::stopTestRecording,
                            onRequestAudioPermission = onRequestAudioPermission,
                            onRequestPhotosPermission = onRequestPhotosPermission,
                            onRequestNotificationPermission = onRequestNotificationPermission,
                            onConfirmNativeKeyOff = viewModel::setNativeKeyOffConfirmed,
                            onSkipBatteryStep = viewModel::setBatteryStepSkipped,
                            onOpenSettings = { activeTab = AppTab.SETTINGS },
                            onCopyFeedback = viewModel::showMessage,
                        )

                        AppTab.TIMELINE -> TimelineScreen(
                            items = timelineItems,
                            hasLoadedTimeline = hasLoadedTimeline,
                            displayState = timelineDisplayState,
                            activeFilter = timelineFilter,
                            galleryGridMode = galleryGridMode,
                            suggestions = suggestions,
                            hiddenSuggestionsCount = hiddenSuggestions.size,
                            settings = settings,
                            playbackStateFlow = viewModel.playbackState,
                            recordingState = recordingState,
                            indexingState = indexingState,
                            runtimeStatus = runtimeStatus,
                            searchState = searchState,
                            savedChatsCount = savedChats.size,
                            thumbFileFor = viewModel::thumbFileFor,
                            onSelectFilter = viewModel::setTimelineFilter,
                            onToggleGalleryGridMode = viewModel::toggleGalleryGridMode,
                            onPickGalleryPhotos = onPickGalleryPhotos,
                            onAddTextNote = viewModel::addTextNote,
                            onUpdateSearchQuery = viewModel::updateSearchQuery,
                            onSelectSearchMode = viewModel::setSearchModePreference,
                            onSubmitSearch = { q, mode -> viewModel.submitSearch(q, mode) },
                            onCancelSearch = viewModel::cancelSearch,
                            onClearSearch = viewModel::clearSearch,
                            onOpenChatHistory = onOpenSavedChats,
                            onOpenInsights = onOpenInsights,
                            onUnloadWarmModels = viewModel::unloadWarmModels,
                            onToggleIndexing = viewModel::toggleIndexing,
                            onTogglePlay = viewModel::togglePlay,
                            onSeek = viewModel::seekPlay,
                            onOpenDetail = { selectedDetailItem = it },
                            onRequestRename = { itemToRename = it },
                            onRequestDelete = { itemToDelete = it },
                            onRemoveMultipleFromTimeline = viewModel::removeItemsFromTimeline,
                            onMoveScreenshotsToTrash = onRequestTrashScreenshots,
                            onBuildShareIntent = viewModel::buildShareIntent,
                            onBuildMultiShareIntent = viewModel::buildMultiShareIntent,
                            onOpenModelSettings = { activeTab = AppTab.SETTINGS },
                        )

                        AppTab.SETTINGS -> SettingsScreen(
                            settings = settings,
                            capabilities = hardwareCapabilities,
                            setupStatus = setupStatus,
                            gemmaModelInfo = gemmaModelInfo,
                            embeddingModelInfo = embeddingModelInfo,
                            parakeetModelInfo = parakeetModelInfo,
                            modelImportState = modelImportState,
                            backupTransferState = backupTransferState,
                            aiBusy = indexingState.isRunning || searchState.isSearching,
                            availableModelFiles = availableModelFiles,
                            modelsDirectoryHint = viewModel.modelsDirectoryHint(),
                            onPickModelFile = onPickModelFile,
                            onSelectScannedModel = viewModel::selectScannedModel,
                            onClearModel = viewModel::clearModel,
                            onScanModels = viewModel::scanModelsDirectory,
                            onSelectGemmaBackend = viewModel::setGemmaBackend,
                            onSelectEmbeddingBackend = viewModel::setEmbeddingBackend,
                            onSelectParakeetBackend = viewModel::setParakeetBackend,
                            onToggleDeleteOriginalAfterImport = viewModel::setDeleteOriginalModelAfterImport,
                            onPurgeAiIndex = viewModel::purgeAiIndexManually,
                            onToggleIndexingReminder = viewModel::setIndexingReminderEnabled,
                            onSelectReminderInterval = viewModel::setIndexingReminderIntervalHours,
                            onSelectReminderWindow = viewModel::setIndexingReminderWindow,
                            onExportBackup = onExportBackup,
                            onImportBackup = onImportBackup,
                            onSelectAudioSource = viewModel::setAudioSource,
                            onSelectSampleRate = viewModel::setSampleRate,
                            onSelectEncoding = viewModel::setEncoding,
                            onSelectChannelMode = viewModel::setChannelMode,
                            onSelectInputDevice = viewModel::setPreferredInputDevice,
                            onTogglePreferExternalMic = viewModel::setPreferExternalMicrophone,
                            onChangeHoldThreshold = viewModel::setHoldThresholdMs,
                            onChangeMultiPressWindow = viewModel::setMultiPressWindowMs,
                            onToggleHaptics = viewModel::setHapticsEnabled,
                            onToggleRecordingPopup = viewModel::setRecordingPopupEnabled,
                            onChangePopupOffset = viewModel::setPopupVerticalOffsetDp,
                            onPreviewPopup = viewModel::previewRecordingPopup,
                            onToggleAlsoSaveTimelineScreenshotsToGallery = viewModel::setAlsoSaveTimelineScreenshotsToGallery,
                            onRefreshDevices = viewModel::refreshSystemState,
                            onCopyFeedback = viewModel::showMessage,
                        )
                    }
                }
            }
        }

        // In-window full-screen modal detail overlay (same Android Window -> zero window flash).
        // Scoped inside its own composable so 25 Hz audio playback updates never recompose UsySnapRoot.
        val activeDetailItem = selectedDetailItem?.let { detail ->
            timelineItems.find { it.id == detail.id } ?: detail
        }
        TimelineDetailOverlayHost(
            item = activeDetailItem,
            playbackStateFlow = viewModel.playbackState,
            thumbFileFor = viewModel::thumbFileFor,
            localImageFileFor = viewModel::localImageFileFor,
            onDismiss = { selectedDetailItem = null },
            onTogglePlay = viewModel::togglePlay,
            onCopyText = { text ->
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("UsySnap text", text))
                viewModel.showMessage("Copied text")
            },
            onScheduleFeedback = viewModel::showMessage,
            onShare = { target ->
                viewModel.buildShareIntent(target)?.let { share ->
                    try {
                        context.startActivity(Intent.createChooser(share, "Share capture"))
                    } catch (_: Exception) {}
                }
            },
            onRename = { target ->
                itemToRename = target
            },
            onDelete = { target ->
                itemToDelete = target
            },
        )

        itemToRename?.let { target ->
            RenameTimelineItemDialog(
                item = target,
                onDismiss = { itemToRename = null },
                onConfirm = { newTitle ->
                    viewModel.renameItem(target, newTitle)
                    itemToRename = null
                },
            )
        }

        itemToDelete?.let { target ->
            DeleteTimelineItemDialog(
                item = target,
                onDismiss = { itemToDelete = null },
                onRemoveFromTimeline = {
                    viewModel.removeItemFromTimeline(target)
                    if (selectedDetailItem?.id == target.id) {
                        selectedDetailItem = null
                    }
                    itemToDelete = null
                },
                onMoveToTrash = {
                    onRequestTrashScreenshots(listOf(target))
                    itemToDelete = null
                },
            )
        }
    }
}

@Composable
private fun TimelineDetailOverlayHost(
    item: TimelineItem?,
    playbackStateFlow: StateFlow<PlaybackState>,
    thumbFileFor: (TimelineItem) -> File?,
    localImageFileFor: (TimelineItem) -> File?,
    onDismiss: () -> Unit,
    onTogglePlay: (TimelineItem) -> Unit,
    onCopyText: (String) -> Unit,
    onScheduleFeedback: (String) -> Unit,
    onShare: (TimelineItem) -> Unit,
    onRename: (TimelineItem) -> Unit,
    onDelete: (TimelineItem) -> Unit,
) {
    // Only subscribe to 25 Hz playbackState while a voice-note detail dialog is actually visible
    val playbackState = if (item?.isVoiceNote == true) {
        playbackStateFlow.collectAsStateWithLifecycle().value
    } else {
        PlaybackState()
    }
    TimelineDetailDialog(
        item = item,
        playbackState = playbackState,
        thumbFileFor = thumbFileFor,
        localImageFileFor = localImageFileFor,
        onDismiss = onDismiss,
        onTogglePlay = onTogglePlay,
        onCopyText = onCopyText,
        onScheduleFeedback = onScheduleFeedback,
        onShare = onShare,
        onRename = onRename,
        onDelete = onDelete,
    )
}
