package uk.usyless.usysnap.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import uk.usyless.usysnap.R
import uk.usyless.usysnap.audio.LiveRecordingState
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.snapkey.ListenerStatus
import uk.usyless.usysnap.system.SetupChecker
import uk.usyless.usysnap.system.SetupStatus

@Composable
fun HomeScreen(
    settings: AppSettings,
    setupStatus: SetupStatus,
    listenerStatus: ListenerStatus,
    recordingState: LiveRecordingState,
    timelineCount: Int,
    onStartListener: () -> Unit,
    onStopListener: () -> Unit,
    onRestartListener: () -> Unit,
    onStopActiveRecording: () -> Unit,
    onTestScreenshot: () -> Unit,
    onStartTestRecording: () -> Unit,
    onStopTestRecording: () -> Unit,
    onRequestAudioPermission: () -> Unit,
    onRequestPhotosPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onConfirmNativeKeyOff: (Boolean) -> Unit,
    onSkipBatteryStep: (Boolean) -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenSettings: () -> Unit,
    onCopyFeedback: (String) -> Unit,
) {
    val context = LocalContext.current
    var showSetupWhenDone by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "UsySnap",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "OPPO Find X9 Pro · Android 17 Snap Key",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Hero status card
        item {
            HeroStatusCard(
                setupStatus = setupStatus,
                listenerStatus = listenerStatus,
                recordingState = recordingState,
                onStartListener = onStartListener,
                onStopListener = onStopListener,
                onRestartListener = onRestartListener,
                onStopActiveRecording = onStopActiveRecording,
            )
        }

        // ColorOS native Snap Key conflict warning
        if (setupStatus.colorOsNativeKeyActive && !setupStatus.nativeKeyOffConfirmed) {
            item {
                ColorOsNativeKeyWarningCard(
                    onOpenSettings = {
                        try { context.startActivity(SetupChecker.phoneSettingsIntent()) } catch (_: Exception) {}
                    },
                    onConfirmOff = { onConfirmNativeKeyOff(true) },
                )
            }
        }

        // Setup guide (expanded automatically whenever any required/recommended step is missing)
        if (!setupStatus.allRecommendedDone || showSetupWhenDone) {
            item {
                SetupGuideCard(
                    setupStatus = setupStatus,
                    onCopyAdbCommand = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("ADB grant", setupStatus.adbGrantCommand))
                        onCopyFeedback("Copied ADB grant command")
                    },
                    onOpenAccessibility = {
                        try { context.startActivity(SetupChecker.accessibilitySettingsIntent()) } catch (_: Exception) {}
                    },
                    onOpenAppInfo = {
                        try { context.startActivity(SetupChecker.appDetailsIntent(context)) } catch (_: Exception) {}
                    },
                    onRequestAudioPermission = onRequestAudioPermission,
                    onRequestPhotosPermission = onRequestPhotosPermission,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onRequestBatteryOptimization = {
                        try { context.startActivity(SetupChecker.batteryOptimizationIntent(context)) } catch (_: Exception) {}
                    },
                    onSkipBatteryStep = { onSkipBatteryStep(true) },
                )
            }
        } else {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check_circle),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "All permissions & Find X9 Pro setup complete",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { showSetupWhenDone = true }) {
                        Text("Guide")
                    }
                }
            }
        }

        // Mapped Snap Key actions
        item {
            Text(
                text = "Snap Key Actions",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        item {
            SinglePressActionCard(
                accessibilityReady = setupStatus.hasAccessibility,
                screenshotsTaken = listenerStatus.screenshotsTaken,
                onTestScreenshot = onTestScreenshot,
                onOpenAccessibility = {
                    try { context.startActivity(SetupChecker.accessibilitySettingsIntent()) } catch (_: Exception) {}
                },
            )
        }

        item {
            DoublePressFlashlightCard(isTorchOn = listenerStatus.isTorchOn)
        }

        item {
            PressAndHoldActionCard(
                settings = settings,
                hasAudioPermission = setupStatus.hasRecordAudio,
                recordingState = recordingState,
                isHandsFreeRecording = listenerStatus.isHandsFreeRecording,
                timelineCount = timelineCount,
                onStartTestRecording = onStartTestRecording,
                onStopTestRecording = onStopTestRecording,
                onOpenTimeline = onOpenTimeline,
                onOpenSettings = onOpenSettings,
            )
        }

        item {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun HeroStatusCard(
    setupStatus: SetupStatus,
    listenerStatus: ListenerStatus,
    recordingState: LiveRecordingState,
    onStartListener: () -> Unit,
    onStopListener: () -> Unit,
    onRestartListener: () -> Unit,
    onStopActiveRecording: () -> Unit,
) {
    val containerColor by animateColorAsState(
        targetValue = when {
            recordingState.isRecording -> MaterialTheme.colorScheme.errorContainer
            listenerStatus.isRunning -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "heroContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            recordingState.isRecording -> MaterialTheme.colorScheme.onErrorContainer
            listenerStatus.isRunning -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurface
        },
        label = "heroContent",
    )

    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = contentColor.copy(alpha = 0.14f),
                    modifier = Modifier.size(48.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(
                                if (recordingState.isRecording) R.drawable.ic_mic else R.drawable.ic_stat_snap,
                            ),
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            recordingState.isRecording && listenerStatus.isHandsFreeRecording -> "Hands-Free Recording"
                            recordingState.isRecording -> "Recording Voice Note"
                            listenerStatus.isRunning -> "Snap Key Active"
                            setupStatus.hasReadLogs -> "Listener Paused"
                            else -> "Setup Needed (${setupStatus.completedStepsCount}/${setupStatus.totalStepsCount})"
                        },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = when {
                            recordingState.isRecording -> {
                                val secs = "%.1fs".format(recordingState.elapsedMs / 1000.0)
                                val src = recordingState.activeSource?.label ?: ""
                                val hint = if (listenerStatus.isHandsFreeRecording) {
                                    "Press Snap Key to stop"
                                } else {
                                    "Release key to save"
                                }
                                "$secs · $src · $hint"
                            }
                            listenerStatus.isRunning -> listenerStatus.lastEventMessage
                            setupStatus.hasReadLogs -> "Start from here so Android 17 grants log & mic access."
                            else -> "Grant READ_LOGS via ADB and enable Screenshot Trigger below."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = contentColor.copy(alpha = 0.85f),
                    )
                }
            }

            if (recordingState.isRecording) {
                LiveAmplitudeMeter(
                    amplitude = recordingState.amplitude,
                    barColor = contentColor,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (recordingState.isRecording && listenerStatus.isHandsFreeRecording) {
                    Button(
                        onClick = onStopActiveRecording,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = contentColor,
                            contentColor = containerColor,
                        ),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_stop),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Stop & Save")
                    }
                } else if (listenerStatus.isRunning) {
                    Button(
                        onClick = onStopListener,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = contentColor,
                            contentColor = containerColor,
                        ),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_stop),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Stop")
                    }
                    OutlinedButton(onClick = onRestartListener) {
                        Icon(
                            painter = painterResource(R.drawable.ic_refresh),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Restart")
                    }
                } else {
                    Button(
                        onClick = onStartListener,
                        enabled = setupStatus.hasReadLogs,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_play),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Start Listening")
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveAmplitudeMeter(
    amplitude: Float,
    barColor: androidx.compose.ui.graphics.Color,
) {
    val animated by animateFloatAsState(targetValue = amplitude.coerceIn(0.06f, 1f), label = "amp")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val weights = listOf(0.35f, 0.55f, 0.78f, 0.92f, 1f, 0.88f, 0.72f, 0.96f, 0.65f, 0.45f, 0.82f, 0.50f)
        weights.forEach { w ->
            val h = (26f * animated * w).coerceIn(4f, 26f)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(h.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(barColor.copy(alpha = 0.85f)),
            )
        }
    }
}

@Composable
private fun ColorOsNativeKeyWarningCard(
    onOpenSettings: () -> Unit,
    onConfirmOff: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = "ColorOS Snap Key Action Still Active",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = "ColorOS currently has its own action assigned to the Snap Key. Open Settings, search \"Snap Key\", and set it to No action / None so only UsySnap responds.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(onClick = onOpenSettings) {
                    Text("Open Settings")
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.pointerInput(Unit) { detectTapGestures { onConfirmOff() } },
                ) {
                    Checkbox(checked = false, onCheckedChange = { if (it) onConfirmOff() })
                    Text("Set to None", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun SetupGuideCard(
    setupStatus: SetupStatus,
    onCopyAdbCommand: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onRequestAudioPermission: () -> Unit,
    onRequestPhotosPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onSkipBatteryStep: () -> Unit,
) {
    ElevatedCard(
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Find X9 Pro Setup Checklist",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )

            // Step 1: READ_LOGS via PC ADB
            SetupStepBlock(
                number = 1,
                title = "Grant Log Reading via PC (ADB)",
                done = setupStatus.hasReadLogs,
                summary = if (setupStatus.hasReadLogs) {
                    "Granted. UsySnap reads only uid=1000 KEYCODE_ACTION_BUTTON_CLICK."
                } else {
                    "UsySnap uses no internet or wireless debugging permissions. Grant READ_LOGS once from your PC:"
                },
            ) {
                if (!setupStatus.hasReadLogs) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "1. Settings → About device → Version → tap Build number 7×.\n" +
                                "2. In Developer options, enable USB debugging.\n" +
                                "3. ColorOS requirement: enable \"Disable permission monitoring\" (or \"Disable system optimisation\" — switch language to English temporarily if hidden; reboot if toggled off & back on).\n" +
                                "4. Plug into PC and run:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = setupStatus.adbGrantCommand,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = onCopyAdbCommand) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_copy),
                                        contentDescription = "Copy ADB command",
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            // Step 2: Accessibility service for native OPPO screenshot
            SetupStepBlock(
                number = 2,
                title = "Native OPPO Screenshot Service",
                done = setupStatus.hasAccessibility,
                summary = if (setupStatus.hasAccessibility) {
                    "Enabled. Single-press triggers ColorOS native screenshot (reads zero screen content)."
                } else {
                    "Enable \"UsySnap Screenshot & Edge Pill\" in Downloaded apps under Accessibility. If greyed out for a sideloaded APK, open App Info → ⋮ → Allow restricted settings first."
                },
            ) {
                if (!setupStatus.hasAccessibility) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onOpenAccessibility) {
                            Text("Accessibility")
                        }
                        OutlinedButton(onClick = onOpenAppInfo) {
                            Text("App Info")
                        }
                    }
                }
            }

            HorizontalDivider()

            // Step 3: Microphone permission
            SetupStepBlock(
                number = 3,
                title = "Microphone Access",
                done = setupStatus.hasRecordAudio,
                summary = if (setupStatus.hasRecordAudio) {
                    "Granted. Ready for press-and-hold raw AudioRecord capture."
                } else {
                    "Required for press-and-hold high-quality voice recording. The green mic dot only lights up while you hold the Snap Key."
                },
            ) {
                if (!setupStatus.hasRecordAudio) {
                    FilledTonalButton(onClick = onRequestAudioPermission) {
                        Text("Allow Microphone")
                    }
                }
            }

            HorizontalDivider()

            // Step 4: Photos / Screenshots access for Timeline capture & Recycling Bin
            SetupStepBlock(
                number = 4,
                title = "Screenshot Timeline Access",
                done = setupStatus.hasReadMediaImages,
                summary = if (setupStatus.hasReadMediaImages) {
                    "Granted. Snap Key screenshots are added to your Timeline automatically."
                } else {
                    "Required so UsySnap can attach Snap Key screenshots from DCIM/Screenshots to your Timeline and move them to the Recycling Bin on request."
                },
            ) {
                if (!setupStatus.hasReadMediaImages) {
                    FilledTonalButton(onClick = onRequestPhotosPermission) {
                        Text("Allow Photos")
                    }
                }
            }

            HorizontalDivider()

            // Step 5: Battery unrestricted on ColorOS
            SetupStepBlock(
                number = 5,
                title = "Keep Alive on ColorOS",
                done = setupStatus.isBatteryUnrestricted,
                summary = if (setupStatus.isBatteryUnrestricted) {
                    "Unrestricted battery active. Tip: also lock UsySnap in Recent Apps."
                } else {
                    "Exempt UsySnap from battery optimization, set Battery usage → Allow background activity / No restrictions, and lock UsySnap in Recents."
                },
            ) {
                if (!setupStatus.isBatteryUnrestricted) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = onRequestBatteryOptimization) {
                            Text("Unrestrict Battery")
                        }
                        TextButton(onClick = onSkipBatteryStep) {
                            Text("Already done")
                        }
                    }
                }
            }

            HorizontalDivider()

            // Optional: Notifications (not required for the listener to stay alive on Android 17)
            SetupStepBlock(
                number = 6,
                title = "Notifications (Optional)",
                done = setupStatus.hasNotifications,
                summary = if (setupStatus.hasNotifications) {
                    "Enabled. To hide the ongoing listener notification while keeping post-reboot reminders, turn off the \"Snap Key Listener\" channel in Notification Settings."
                } else {
                    "Optional: UsySnap works silently without notifications. Enable only if you want a tap-to-resume reminder after rebooting."
                },
            ) {
                if (!setupStatus.hasNotifications) {
                    OutlinedButton(onClick = onRequestNotificationPermission) {
                        Text("Allow (Optional)")
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupStepBlock(
    number: Int,
    title: String,
    done: Boolean,
    summary: String,
    actions: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (done) {
                Icon(
                    painter = painterResource(R.drawable.ic_check_circle),
                    contentDescription = "Done",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            } else {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.size(22.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = number.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        actions()
    }
}

@Composable
private fun SinglePressActionCard(
    accessibilityReady: Boolean,
    screenshotsTaken: Int,
    onTestScreenshot: () -> Unit,
    onOpenAccessibility: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FilledTonalIconButton(onClick = onTestScreenshot) {
                    Icon(
                        painter = painterResource(R.drawable.ic_screenshot),
                        contentDescription = null,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Single Press",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Native OPPO Screenshot",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Only fires when screen is on. Triggers ColorOS native screenshot with preview & scroll capture.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (accessibilityReady) {
                    OutlinedButton(onClick = onTestScreenshot) {
                        Text("Test Screenshot")
                    }
                } else {
                    FilledTonalButton(onClick = onOpenAccessibility) {
                        Text("Enable Service")
                    }
                }
                if (screenshotsTaken > 0) {
                    AssistChip(
                        onClick = {},
                        label = { Text("$screenshotsTaken taken") },
                    )
                }
            }
        }
    }
}

@Composable
private fun DoublePressFlashlightCard(
    isTorchOn: Boolean,
) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FilledTonalIconButton(onClick = {}) {
                Icon(
                    painter = painterResource(R.drawable.ic_flashlight),
                    contentDescription = null,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Double Press",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = if (isTorchOn) "Flashlight (On)" else "Toggle Flashlight",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Works even with the screen off. Zero extra permissions required.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PressAndHoldActionCard(
    settings: AppSettings,
    hasAudioPermission: Boolean,
    recordingState: LiveRecordingState,
    isHandsFreeRecording: Boolean,
    timelineCount: Int,
    onStartTestRecording: () -> Unit,
    onStopTestRecording: () -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FilledTonalIconButton(onClick = onOpenSettings) {
                    Icon(
                        painter = painterResource(R.drawable.ic_mic),
                        contentDescription = null,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Press & Hold (${settings.holdThresholdMs} ms) · Triple Press (Hands-Free)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = if (isHandsFreeRecording) "Voice Note (Hands-Free Active)" else "Studio Voice Note",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${settings.audioSource.label} · ${settings.sampleRate.label} · ${settings.encoding.shortLabel} · ${settings.channelMode.label}. Triple-press to start hands-free, press once to stop.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Interactive hold-to-test mic pill
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (recordingState.isRecording) {
                        MaterialTheme.colorScheme.error
                    } else if (hasAudioPermission) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    contentColor = if (recordingState.isRecording) {
                        MaterialTheme.colorScheme.onError
                    } else if (hasAudioPermission) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.pointerInput(hasAudioPermission) {
                        if (!hasAudioPermission) return@pointerInput
                        detectTapGestures(
                            onPress = {
                                onStartTestRecording()
                                tryAwaitRelease()
                                onStopTestRecording()
                            },
                        )
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_mic),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (recordingState.isRecording) "Release to Save" else "Hold to Test Mic",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }

                TextButton(onClick = onOpenSettings) {
                    Text("Input")
                }

                if (timelineCount > 0) {
                    TextButton(onClick = onOpenTimeline) {
                        Text("$timelineCount in Timeline")
                    }
                }
            }
        }
    }
}
