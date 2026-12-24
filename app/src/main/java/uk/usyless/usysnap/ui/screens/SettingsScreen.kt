package uk.usyless.usysnap.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import uk.usyless.usysnap.R
import uk.usyless.usysnap.audio.AudioHardwareCapabilities
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.AudioEncodingOption
import uk.usyless.usysnap.data.AudioSourceOption
import uk.usyless.usysnap.data.ChannelModeOption
import uk.usyless.usysnap.data.SampleRateOption
import uk.usyless.usysnap.snapkey.SnapKeyLogParser
import uk.usyless.usysnap.system.SetupStatus
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    capabilities: AudioHardwareCapabilities,
    setupStatus: SetupStatus,
    onSelectAudioSource: (AudioSourceOption) -> Unit,
    onSelectSampleRate: (SampleRateOption) -> Unit,
    onSelectEncoding: (AudioEncodingOption) -> Unit,
    onSelectChannelMode: (ChannelModeOption) -> Unit,
    onSelectInputDevice: (Int?) -> Unit,
    onChangeHoldThreshold: (Long) -> Unit,
    onChangeMultiPressWindow: (Long) -> Unit,
    onToggleHaptics: (Boolean) -> Unit,
    onToggleRecordingPopup: (Boolean) -> Unit,
    onChangePopupOffset: (Int) -> Unit,
    onPreviewPopup: (Int) -> Unit,
    onRefreshDevices: () -> Unit,
    onCopyFeedback: (String) -> Unit,
) {
    val context = LocalContext.current

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Audio & Key",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Configure raw AudioRecord microphone capture & Snap Key timing",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // AudioRecord input source selector
        item {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "AudioRecord Input Source",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Try Unprocessed (Raw) or Camcorder on the Find X9 Pro to bypass low-bitrate voice-call mic filtering.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(4.dp))

                    AudioSourceOption.entries.forEachIndexed { index, option ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectAudioSource(option) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RadioButton(
                                selected = settings.audioSource == option,
                                onClick = { onSelectAudioSource(option) },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = option.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    if (option == AudioSourceOption.UNPROCESSED) {
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (capabilities.supportsUnprocessed) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainerHighest
                                            },
                                        ) {
                                            Text(
                                                text = if (capabilities.supportsUnprocessed) "HW Supported" else "Fallback Check",
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = option.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Capture format: sample rate, bit depth, channels
        item {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Output Format (AAC M4A & Lossless WAV)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )

                    Text(
                        text = "Sample Rate (hardware native: ${capabilities.nativeSampleRateHz / 1000} kHz)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SampleRateOption.entries.forEach { rate ->
                            FilterChip(
                                selected = settings.sampleRate == rate,
                                onClick = { onSelectSampleRate(rate) },
                                label = { Text(rate.label) },
                            )
                        }
                    }
                    Text(
                        text = settings.sampleRate.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Text(
                        text = "Format & Quality",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AudioEncodingOption.entries.forEach { enc ->
                            FilterChip(
                                selected = settings.encoding == enc,
                                onClick = { onSelectEncoding(enc) },
                                label = { Text(enc.label) },
                            )
                        }
                    }
                    Text(
                        text = settings.encoding.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Text(
                        text = "Channels",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ChannelModeOption.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.channelMode == mode,
                                onClick = { onSelectChannelMode(mode) },
                                label = { Text(mode.label) },
                            )
                        }
                    }
                    Text(
                        text = settings.channelMode.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Preferred microphone hardware device
        item {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Preferred Microphone Device",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        TextButton(onClick = onRefreshDevices) {
                            Text("Refresh")
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectInputDevice(null) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RadioButton(
                            selected = settings.preferredInputDeviceId == null,
                            onClick = { onSelectInputDevice(null) },
                        )
                        Column {
                            Text("Auto (Recommended)", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Lets AudioRecord pick the best capsule for the selected source.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    capabilities.inputDevices.forEach { dev ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectInputDevice(dev.id) }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RadioButton(
                                selected = settings.preferredInputDeviceId == dev.id,
                                onClick = { onSelectInputDevice(dev.id) },
                            )
                            Column {
                                Text(dev.label, style = MaterialTheme.typography.titleSmall)
                                if (dev.detail.isNotEmpty()) {
                                    Text(
                                        dev.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Snap Key tuning
        item {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Snap Key Behavior",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )

                    Column {
                        val sliderState = rememberSliderState(
                            settings.holdThresholdMs.toFloat(),
                            0,
                            150f..600f,
                        )
                        LaunchedEffect(settings.holdThresholdMs) {
                            val target = settings.holdThresholdMs.toFloat()
                            if (kotlin.math.abs(sliderState.value - target) >= 10f) {
                                sliderState.value = target
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Hold Threshold", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${((sliderState.value / 10f).roundToLong() * 10L)} ms",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = "How long you hold the Snap Key before voice recording starts. Shorter presses trigger an instant screenshot on release.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Slider(
                            state = sliderState,
                            onValueChange = { sliderState.value = it },
                            onValueChangeFinished = {
                                onChangeHoldThreshold(((sliderState.value / 10f).roundToLong() * 10L))
                            },
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Column {
                        val multiSlider = rememberSliderState(
                            settings.multiPressWindowMs.toFloat(),
                            0,
                            200f..450f,
                        )
                        LaunchedEffect(settings.multiPressWindowMs) {
                            val target = settings.multiPressWindowMs.toFloat()
                            if (kotlin.math.abs(multiSlider.value - target) >= 10f) {
                                multiSlider.value = target
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Multi-Press Window", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${((multiSlider.value / 10f).roundToLong() * 10L)} ms",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = "Max gap between clicks for double-press (flashlight) and triple-press (hands-free recording). Lower values make single-press screenshots snappier.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Slider(
                            state = multiSlider,
                            onValueChange = { multiSlider.value = it },
                            onValueChangeFinished = {
                                onChangeMultiPressWindow(((multiSlider.value / 10f).roundToLong() * 10L))
                            },
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleHaptics(!settings.hapticsEnabled) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Recording Haptics", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Crisp vibration tick when recording starts and double-tick when saved.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.hapticsEnabled,
                            onCheckedChange = onToggleHaptics,
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleRecordingPopup(!settings.recordingPopupEnabled) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Snap Key Edge Popup", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Shows a live recording animation docked to the left bezel right next to the Find X9 Pro Snap Key (22.3% from top).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.recordingPopupEnabled,
                            onCheckedChange = onToggleRecordingPopup,
                        )
                    }

                    if (settings.recordingPopupEnabled) {
                        val offsetSlider = rememberSliderState(
                            settings.popupVerticalOffsetDp.toFloat(),
                            0,
                            -48f..48f,
                        )
                        LaunchedEffect(settings.popupVerticalOffsetDp) {
                            val target = settings.popupVerticalOffsetDp.toFloat()
                            if (kotlin.math.abs(offsetSlider.value - target) >= 1f) {
                                offsetSlider.value = target
                            }
                        }
                        val liveOffset = offsetSlider.value.roundToInt()

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("Vertical Fine-Tune", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = if (liveOffset == 0) {
                                        "0 dp (Find X9 Pro default)"
                                    } else if (liveOffset > 0) {
                                        "+$liveOffset dp (lower)"
                                    } else {
                                        "$liveOffset dp (higher)"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Slider(
                                state = offsetSlider,
                                onValueChange = {
                                    offsetSlider.value = it
                                    onPreviewPopup(it.roundToInt())
                                },
                                onValueChangeFinished = {
                                    onChangePopupOffset(offsetSlider.value.roundToInt())
                                },
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(onClick = { onPreviewPopup(liveOffset) }) {
                                    Text("Preview Next to Key")
                                }
                                if (settings.popupVerticalOffsetDp != 0) {
                                    OutlinedButton(
                                        onClick = {
                                            offsetSlider.value = 0f
                                            onChangePopupOffset(0)
                                            onPreviewPopup(0)
                                        },
                                    ) {
                                        Text("Reset")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Find X9 Pro logcat specificity & diagnostics
        item {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "OPPO Find X9 Pro Diagnostics",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = setupStatus.deviceSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Dedicated logcat filter (zero wakeups when idle):",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = SnapKeyLogParser.logcatCommand().joinToString(" "),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.padding(10.dp),
                        )
                    }

                    Text(
                        text = "Hide ongoing notification:",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "On Android 17 you can disable the \"Snap Key Listener\" channel (or all UsySnap notifications) without stopping background listening.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = {
                            try {
                                context.startActivity(uk.usyless.usysnap.system.SetupChecker.notificationSettingsIntent(context))
                            } catch (_: Exception) {}
                        },
                    ) {
                        Text("Open Notification Channels")
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Text(
                        text = "ADB permission command:",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = setupStatus.adbGrantCommand,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = {
                                    val cm = context.getSystemService(ClipboardManager::class.java)
                                    cm?.setPrimaryClip(ClipData.newPlainText("ADB grant", setupStatus.adbGrantCommand))
                                    onCopyFeedback("Copied ADB grant command")
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_copy),
                                    contentDescription = "Copy command",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(8.dp)) }
    }
}
