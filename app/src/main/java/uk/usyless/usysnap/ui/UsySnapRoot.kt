package uk.usyless.usysnap.ui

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uk.usyless.usysnap.R
import uk.usyless.usysnap.ai.ModelSlot
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.ui.screens.HomeScreen
import uk.usyless.usysnap.ui.screens.SettingsScreen
import uk.usyless.usysnap.ui.screens.TimelineScreen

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
    onRequestTrashScreenshots: (List<TimelineItem>) -> Unit,
) {
    var activeTab by rememberSaveable { mutableStateOf(AppTab.TIMELINE) }
    val snackbarHostState = remember { SnackbarHostState() }

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val setupStatus by viewModel.setupStatus.collectAsStateWithLifecycle()
    val listenerStatus by viewModel.listenerStatus.collectAsStateWithLifecycle()
    val recordingState by viewModel.recordingState.collectAsStateWithLifecycle()
    val timelineItems by viewModel.timelineItems.collectAsStateWithLifecycle()
    val suggestions by viewModel.suggestions.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val indexingState by viewModel.indexingState.collectAsStateWithLifecycle()
    val runtimeStatus by viewModel.modelRuntimeStatus.collectAsStateWithLifecycle()
    val searchState by viewModel.searchState.collectAsStateWithLifecycle()
    val activeChat by viewModel.activeChat.collectAsStateWithLifecycle()
    val savedChats by viewModel.savedChats.collectAsStateWithLifecycle()
    val modelImportState by viewModel.modelImportState.collectAsStateWithLifecycle()
    val gemmaModelInfo by viewModel.gemmaModelInfo.collectAsStateWithLifecycle()
    val embeddingModelInfo by viewModel.embeddingModelInfo.collectAsStateWithLifecycle()
    val availableModelFiles by viewModel.availableModelFiles.collectAsStateWithLifecycle()
    val hardwareCapabilities by viewModel.hardwareCapabilities.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        if (!setupStatus.isCoreReady) {
            activeTab = AppTab.HOME
        }
    }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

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
                                        tab == AppTab.TIMELINE && timelineItems.isNotEmpty() -> {
                                            Badge { Text(timelineItems.size.coerceAtMost(99).toString()) }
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
            when (activeTab) {
                AppTab.HOME -> HomeScreen(
                    settings = settings,
                    setupStatus = setupStatus,
                    listenerStatus = listenerStatus,
                    recordingState = recordingState,
                    timelineCount = timelineItems.size,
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
                    onOpenTimeline = { activeTab = AppTab.TIMELINE },
                    onOpenSettings = { activeTab = AppTab.SETTINGS },
                    onCopyFeedback = viewModel::showMessage,
                )

                AppTab.TIMELINE -> TimelineScreen(
                    items = timelineItems,
                    suggestions = suggestions,
                    settings = settings,
                    playbackState = playbackState,
                    recordingState = recordingState,
                    indexingState = indexingState,
                    runtimeStatus = runtimeStatus,
                    searchState = searchState,
                    activeChat = activeChat,
                    savedChats = savedChats,
                    thumbFileFor = viewModel::thumbFileFor,
                    onUpdateSearchQuery = viewModel::updateSearchQuery,
                    onSelectSearchMode = viewModel::setSearchModePreference,
                    onSubmitSearch = { q, mode -> viewModel.submitSearch(q, mode) },
                    onSubmitFollowUp = { q ->
                        viewModel.submitSearch(
                            explicitQuery = q,
                            explicitMode = uk.usyless.usysnap.ai.SearchModePreference.ASK_LLM,
                            continueActiveChat = true,
                        )
                    },
                    onCancelSearch = viewModel::cancelSearch,
                    onClearSearch = viewModel::clearSearch,
                    onToggleSaveChat = viewModel::toggleSaveActiveChat,
                    onOpenSavedChat = viewModel::openSavedChat,
                    onDeleteSavedChat = viewModel::deleteSavedChat,
                    onUnloadWarmModels = viewModel::unloadWarmModels,
                    onToggleIndexing = viewModel::toggleIndexing,
                    onDismissSuggestion = viewModel::dismissSuggestion,
                    onTogglePlay = viewModel::togglePlay,
                    onSeek = viewModel::seekPlay,
                    onRename = viewModel::renameItem,
                    onRemoveFromTimeline = viewModel::removeItemFromTimeline,
                    onRemoveMultipleFromTimeline = viewModel::removeItemsFromTimeline,
                    onMoveScreenshotsToTrash = onRequestTrashScreenshots,
                    onBuildShareIntent = viewModel::buildShareIntent,
                    onBuildMultiShareIntent = viewModel::buildMultiShareIntent,
                    onOpenModelSettings = { activeTab = AppTab.SETTINGS },
                    onCopyFeedback = viewModel::showMessage,
                )

                AppTab.SETTINGS -> SettingsScreen(
                    settings = settings,
                    capabilities = hardwareCapabilities,
                    setupStatus = setupStatus,
                    gemmaModelInfo = gemmaModelInfo,
                    embeddingModelInfo = embeddingModelInfo,
                    modelImportState = modelImportState,
                    availableModelFiles = availableModelFiles,
                    modelsDirectoryHint = viewModel.modelsDirectoryHint(),
                    onPickModelFile = onPickModelFile,
                    onSelectScannedModel = viewModel::selectScannedModel,
                    onClearModel = viewModel::clearModel,
                    onScanModels = viewModel::scanModelsDirectory,
                    onSelectGemmaBackend = viewModel::setGemmaBackend,
                    onSelectEmbeddingBackend = viewModel::setEmbeddingBackend,
                    onChangeTranscriptionLanguage = viewModel::setTranscriptionLanguage,
                    onToggleDeleteOriginalAfterImport = viewModel::setDeleteOriginalModelAfterImport,
                    onPurgeAiIndex = viewModel::purgeAiIndexManually,
                    onSelectAudioSource = viewModel::setAudioSource,
                    onSelectSampleRate = viewModel::setSampleRate,
                    onSelectEncoding = viewModel::setEncoding,
                    onSelectChannelMode = viewModel::setChannelMode,
                    onSelectInputDevice = viewModel::setPreferredInputDevice,
                    onChangeHoldThreshold = viewModel::setHoldThresholdMs,
                    onChangeMultiPressWindow = viewModel::setMultiPressWindowMs,
                    onToggleHaptics = viewModel::setHapticsEnabled,
                    onToggleRecordingPopup = viewModel::setRecordingPopupEnabled,
                    onChangePopupOffset = viewModel::setPopupVerticalOffsetDp,
                    onPreviewPopup = viewModel::previewRecordingPopup,
                    onRefreshDevices = viewModel::refreshSystemState,
                    onCopyFeedback = viewModel::showMessage,
                )
            }
        }
    }
}
