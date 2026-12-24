package uk.usyless.usysnap.ui

import androidx.compose.foundation.layout.Box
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
import uk.usyless.usysnap.ui.screens.HomeScreen
import uk.usyless.usysnap.ui.screens.RecordingsScreen
import uk.usyless.usysnap.ui.screens.SettingsScreen

private enum class AppTab(val label: String, val iconRes: Int) {
    HOME("Snap Key", R.drawable.ic_home),
    RECORDINGS("Recordings", R.drawable.ic_waveform),
    SETTINGS("Audio & Key", R.drawable.ic_tune),
}

@Composable
fun UsySnapRoot(
    viewModel: MainViewModel,
    onRequestAudioPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
) {
    var activeTab by rememberSaveable { mutableStateOf(AppTab.HOME) }
    val snackbarHostState = remember { SnackbarHostState() }

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val setupStatus by viewModel.setupStatus.collectAsStateWithLifecycle()
    val listenerStatus by viewModel.listenerStatus.collectAsStateWithLifecycle()
    val recordingState by viewModel.recordingState.collectAsStateWithLifecycle()
    val recordings by viewModel.recordings.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val hardwareCapabilities by viewModel.hardwareCapabilities.collectAsStateWithLifecycle()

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
                                        tab == AppTab.RECORDINGS && recordings.isNotEmpty() -> {
                                            Badge { Text(recordings.size.coerceAtMost(99).toString()) }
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
                .padding(innerPadding),
        ) {
            when (activeTab) {
                AppTab.HOME -> HomeScreen(
                    settings = settings,
                    setupStatus = setupStatus,
                    listenerStatus = listenerStatus,
                    recordingState = recordingState,
                    recordingsCount = recordings.size,
                    onStartListener = viewModel::startListener,
                    onStopListener = viewModel::stopListener,
                    onRestartListener = viewModel::restartListener,
                    onStopActiveRecording = viewModel::stopActiveRecording,
                    onTestScreenshot = viewModel::testScreenshot,
                    onStartTestRecording = viewModel::startTestRecording,
                    onStopTestRecording = viewModel::stopTestRecording,
                    onRequestAudioPermission = onRequestAudioPermission,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onConfirmNativeKeyOff = viewModel::setNativeKeyOffConfirmed,
                    onSkipBatteryStep = viewModel::setBatteryStepSkipped,
                    onOpenRecordings = { activeTab = AppTab.RECORDINGS },
                    onOpenAudioSettings = { activeTab = AppTab.SETTINGS },
                    onCopyFeedback = viewModel::showMessage,
                )

                AppTab.RECORDINGS -> RecordingsScreen(
                    recordings = recordings,
                    playbackState = playbackState,
                    recordingState = recordingState,
                    onTogglePlay = viewModel::togglePlay,
                    onSeek = viewModel::seekPlay,
                    onRename = viewModel::renameNote,
                    onDelete = viewModel::deleteNote,
                    onBuildShareIntent = viewModel::buildShareIntent,
                )

                AppTab.SETTINGS -> SettingsScreen(
                    settings = settings,
                    capabilities = hardwareCapabilities,
                    setupStatus = setupStatus,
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
