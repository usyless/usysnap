package uk.usyless.usysnap.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import uk.usyless.usysnap.R
import uk.usyless.usysnap.ai.EmbeddingRunner
import uk.usyless.usysnap.ai.InspectedModelInfo
import uk.usyless.usysnap.ai.ModelDownloadOption
import uk.usyless.usysnap.ai.ModelSlot
import uk.usyless.usysnap.ai.ModelStorageManager
import uk.usyless.usysnap.audio.AudioHardwareCapabilities
import uk.usyless.usysnap.data.AcceleratorBackend
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.AudioEncodingOption
import uk.usyless.usysnap.data.AudioSourceOption
import uk.usyless.usysnap.data.ChannelModeOption
import uk.usyless.usysnap.data.SampleRateOption
import uk.usyless.usysnap.snapkey.SnapKeyLogParser
import uk.usyless.usysnap.system.IndexingReminderScheduler
import uk.usyless.usysnap.system.SetupStatus
import uk.usyless.usysnap.ui.BackupTransferState
import uk.usyless.usysnap.ui.ModelImportState
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    capabilities: AudioHardwareCapabilities,
    setupStatus: SetupStatus,
    gemmaModelInfo: InspectedModelInfo?,
    embeddingModelInfo: InspectedModelInfo?,
    parakeetModelInfo: InspectedModelInfo?,
    modelImportState: ModelImportState,
    backupTransferState: BackupTransferState,
    aiBusy: Boolean,
    availableModelFiles: List<File>,
    modelsDirectoryHint: String,
    onPickModelFile: (ModelSlot) -> Unit,
    onSelectScannedModel: (File, ModelSlot) -> Unit,
    onClearModel: (ModelSlot) -> Unit,
    onScanModels: () -> Unit,
    onSelectGemmaBackend: (AcceleratorBackend) -> Unit,
    onSelectEmbeddingBackend: (AcceleratorBackend) -> Unit,
    onSelectParakeetBackend: (AcceleratorBackend) -> Unit,
    onToggleDeleteOriginalAfterImport: (Boolean) -> Unit,
    onPurgeAiIndex: () -> Unit,
    onToggleIndexingReminder: (Boolean) -> Unit,
    onSelectReminderInterval: (Int) -> Unit,
    onSelectReminderWindow: (Int, Int) -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onSelectAudioSource: (AudioSourceOption) -> Unit,
    onSelectSampleRate: (SampleRateOption) -> Unit,
    onSelectEncoding: (AudioEncodingOption) -> Unit,
    onSelectChannelMode: (ChannelModeOption) -> Unit,
    onSelectInputDevice: (Int?) -> Unit,
    onTogglePreferExternalMic: (Boolean) -> Unit,
    onChangeHoldThreshold: (Long) -> Unit,
    onChangeMultiPressWindow: (Long) -> Unit,
    onToggleHaptics: (Boolean) -> Unit,
    onToggleRecordingPopup: (Boolean) -> Unit,
    onChangePopupOffset: (Int) -> Unit,
    onPreviewPopup: (Int, Boolean) -> Unit,
    onToggleAlsoSaveTimelineScreenshotsToGallery: (Boolean) -> Unit,
    onRefreshDevices: () -> Unit,
    onCopyFeedback: (String) -> Unit,
) {
    val context = LocalContext.current
    var scanSlotDialog by remember { mutableStateOf<ModelSlot?>(null) }
    var confirmPurgeDialog by remember { mutableStateOf(false) }
    var confirmImportBackupDialog by remember { mutableStateOf(false) }
    var pickingHourTarget by remember { mutableStateOf<String?>(null) } // "start" or "end"

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
            )
        }

        // On-Device AI Models (LiteRT-LM) Section
        item {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "AI Models",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "All 3 models are required for indexing. Changing a model resets the AI index.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (modelImportState.isImporting) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = modelImportState.statusText,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (modelImportState.totalBytes > 0L) {
                                    LinearProgressIndicator(
                                        progress = { modelImportState.progress },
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

                    val modelControlsLocked = modelImportState.isImporting || backupTransferState.isRunning || aiBusy

                    val parakeetDefaultBackend = if (
                        settings.parakeetModelName == null && settings.parakeetModelPath == null ||
                        ModelStorageManager.prefersNpuBackend(
                            settings.parakeetModelName ?: settings.parakeetModelPath,
                            parakeetModelInfo?.textBackends.orEmpty(),
                        )
                    ) {
                        AcceleratorBackend.NPU
                    } else {
                        AcceleratorBackend.CPU
                    }

                    ModelSlotConfigBlock(
                        slot = ModelSlot.PARAKEET_ASR,
                        title = "Parakeet TDT 0.6B v3 (Voice Transcription · Required)",
                        subtitleHint = "Auto-detects 25 European languages with punctuation & capitalization.",
                        selectedName = settings.parakeetModelName,
                        inspectedInfo = parakeetModelInfo,
                        selectedBackend = settings.parakeetBackend,
                        defaultBackend = parakeetDefaultBackend,
                        downloadOptions = ModelStorageManager.PARAKEET_DOWNLOAD_LINKS,
                        controlsLocked = modelControlsLocked,
                        onPickFile = { onPickModelFile(ModelSlot.PARAKEET_ASR) },
                        onScanFolder = {
                            onScanModels()
                            scanSlotDialog = ModelSlot.PARAKEET_ASR
                        },
                        onClear = { onClearModel(ModelSlot.PARAKEET_ASR) },
                        onSelectBackend = onSelectParakeetBackend,
                        onOpenUrl = { url ->
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (_: Exception) {
                                onCopyFeedback("Could not open browser")
                            }
                        },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    ModelSlotConfigBlock(
                        slot = ModelSlot.GEMMA_LLM,
                        title = "Gemma 4 E4B (OCR, Summaries & Chat · Required)",
                        selectedName = settings.gemmaModelName,
                        inspectedInfo = gemmaModelInfo,
                        selectedBackend = settings.gemmaBackend,
                        defaultBackend = AcceleratorBackend.GPU,
                        downloadOptions = ModelStorageManager.GEMMA_DOWNLOAD_LINKS,
                        controlsLocked = modelControlsLocked,
                        onPickFile = { onPickModelFile(ModelSlot.GEMMA_LLM) },
                        onScanFolder = {
                            onScanModels()
                            scanSlotDialog = ModelSlot.GEMMA_LLM
                        },
                        onClear = { onClearModel(ModelSlot.GEMMA_LLM) },
                        onSelectBackend = onSelectGemmaBackend,
                        onOpenUrl = { url ->
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (_: Exception) {
                                onCopyFeedback("Could not open browser")
                            }
                        },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    val embeddingDefaultBackend = if (
                        ModelStorageManager.prefersNpuBackend(
                            settings.embeddingModelName ?: settings.embeddingModelPath,
                            embeddingModelInfo?.textBackends.orEmpty(),
                        )
                    ) {
                        AcceleratorBackend.NPU
                    } else {
                        AcceleratorBackend.GPU
                    }

                    ModelSlotConfigBlock(
                        slot = ModelSlot.EMBEDDING,
                        title = "EmbeddingGemma 2 (Text + Vision · Required)",
                        subtitleHint = "Requires a Text + Vision (or Text + Vision + Audio) bundle. Text-only bundles are not supported.",
                        selectedName = settings.embeddingModelName,
                        inspectedInfo = embeddingModelInfo,
                        selectedBackend = settings.embeddingBackend,
                        defaultBackend = embeddingDefaultBackend,
                        downloadOptions = ModelStorageManager.EMBEDDING_DOWNLOAD_LINKS,
                        controlsLocked = modelControlsLocked,
                        onPickFile = { onPickModelFile(ModelSlot.EMBEDDING) },
                        onScanFolder = {
                            onScanModels()
                            scanSlotDialog = ModelSlot.EMBEDDING
                        },
                        onClear = { onClearModel(ModelSlot.EMBEDDING) },
                        onSelectBackend = onSelectEmbeddingBackend,
                        onOpenUrl = { url ->
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            } catch (_: Exception) {
                                onCopyFeedback("Could not open browser")
                            }
                        },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                        ) {
                            Text(
                                text = "Delete original after import",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Remove source file after importing to save space.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.deleteOriginalModelAfterImport,
                            onCheckedChange = onToggleDeleteOriginalAfterImport,
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    // Direct drop folder hint for ADB / USB copy (avoids duplicating 3.65 GB)
                    Text(
                        text = "Models Folder",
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
                                text = modelsDirectoryHint,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = {
                                    val cm = context.getSystemService(ClipboardManager::class.java)
                                    cm?.setPrimaryClip(ClipData.newPlainText("Models path", modelsDirectoryHint))
                                    onCopyFeedback("Copied models folder path")
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_copy),
                                    contentDescription = "Copy path",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(
                            onClick = { confirmPurgeDialog = true },
                            enabled = !modelControlsLocked,
                        ) {
                            Text("Purge AI Index & Suggestions", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }

        // Periodic Indexing Reminder Notifications (with Hourly Gate)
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
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleIndexingReminder(!settings.indexingReminderEnabled) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Indexing Reminders",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                        )
                        Switch(
                            checked = settings.indexingReminderEnabled,
                            onCheckedChange = onToggleIndexingReminder,
                        )
                    }

                    if (settings.indexingReminderEnabled) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        Text(
                            text = "Interval",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(2, 4, 6, 8).forEach { hours ->
                                FilterChip(
                                    selected = settings.indexingReminderIntervalHours == hours,
                                    onClick = { onSelectReminderInterval(hours) },
                                    label = { Text(if (hours == 4) "Every 4h (Default)" else "Every ${hours}h") },
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        val startLabel = IndexingReminderScheduler.formatHourLabel(settings.indexingReminderStartHour)
                        val endLabel = IndexingReminderScheduler.formatHourLabel(settings.indexingReminderEndHour)
                        Text(
                            text = "Allowed Hours",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (settings.indexingReminderStartHour == settings.indexingReminderEndHour) {
                            Text(
                                text = "All day (24 hours)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { pickingHourTarget = "start" },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("From: $startLabel")
                            }
                            FilledTonalButton(
                                onClick = { pickingHourTarget = "end" },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("To: $endLabel")
                            }
                        }
                    }
                }
            }
        }

        // Global Data Export & Import Backup Card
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
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Backup & Restore",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Exports timeline, media, chats, and settings to a .zip archive (excludes AI models).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (backupTransferState.isRunning) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = backupTransferState.statusText.ifBlank {
                                        if (backupTransferState.isExporting) "Exporting backup…" else "Importing backup…"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp)),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        FilledTonalButton(
                            onClick = onExportBackup,
                            enabled = !backupTransferState.isRunning && !modelImportState.isImporting,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_upload),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Export .zip")
                        }
                        OutlinedButton(
                            onClick = { confirmImportBackupDialog = true },
                            enabled = !backupTransferState.isRunning && !modelImportState.isImporting && !aiBusy,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_download),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Import .zip")
                        }
                    }
                }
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
                        text = "Microphone Input",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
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
                        text = "Audio Format",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )

                    Text(
                        text = "Sample Rate · ${capabilities.nativeSampleRateHz / 1000} kHz native",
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
                            .clickable { onTogglePreferExternalMic(!settings.preferExternalMicrophone) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                        ) {
                            Text("Prefer external", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Use a connected external mic when available, otherwise fall back to your selection below.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.preferExternalMicrophone,
                            onCheckedChange = onTogglePreferExternalMic,
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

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
                        Text("Auto (Recommended)", style = MaterialTheme.typography.titleSmall)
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
                            text = "Hold duration before voice recording starts.",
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
                            text = "Max gap between clicks for double and triple press.",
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
                            .clickable {
                                onToggleAlsoSaveTimelineScreenshotsToGallery(
                                    !settings.alsoSaveTimelineScreenshotsToGallery,
                                )
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                        ) {
                            Text(
                                "Save Timeline Screenshots to Gallery",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                "Also save a copy to Pictures/Screenshots when storing in Timeline.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.alsoSaveTimelineScreenshotsToGallery,
                            onCheckedChange = onToggleAlsoSaveTimelineScreenshotsToGallery,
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
                                "Vibrate when recording starts and stops.",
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
                                "Show recording indicator next to the Snap Key.",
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
                                        "0 dp (Default)"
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
                                    val prevRounded = offsetSlider.value.roundToInt()
                                    offsetSlider.value = it
                                    val nextRounded = it.roundToInt()
                                    if (setupStatus.hasAccessibility && nextRounded != prevRounded) {
                                        onPreviewPopup(nextRounded, false)
                                    }
                                },
                                onValueChangeFinished = {
                                    onChangePopupOffset(offsetSlider.value.roundToInt())
                                },
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(onClick = { onPreviewPopup(liveOffset, true) }) {
                                    Text("Preview")
                                }
                                if (settings.popupVerticalOffsetDp != 0) {
                                    OutlinedButton(
                                        onClick = {
                                            offsetSlider.value = 0f
                                            onChangePopupOffset(0)
                                            if (setupStatus.hasAccessibility) {
                                                onPreviewPopup(0, false)
                                            }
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
                        text = "Diagnostics",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = setupStatus.deviceSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Logcat filter",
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
                        text = "Notifications",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Disable the \"Snap Key Listener\" channel to hide the ongoing notification.",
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
                        Text("Notification Channels")
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Text(
                        text = "ADB command",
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

    // Dialog to select an already-dropped model file in app's models/ folder
    scanSlotDialog?.let { slot ->
        val matchingFiles = availableModelFiles.filter {
            it.name.endsWith(slot.fileExtension, ignoreCase = true)
        }
        AlertDialog(
            onDismissRequest = { scanSlotDialog = null },
            title = { Text("Select ${slot.label} from Folder") },
            text = {
                if (matchingFiles.isEmpty()) {
                    Text("No ${slot.fileExtension} files found in:\n$modelsDirectoryHint\n\nDownload a model from Hugging Face and either use Pick ${slot.fileExtension} or push it here via USB/ADB.")
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        matchingFiles.forEach { file ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onSelectScannedModel(file, slot)
                                        scanSlotDialog = null
                                    },
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(
                                        text = file.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = formatModelSize(file.length()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { scanSlotDialog = null }) { Text("Close") }
            },
        )
    }

    if (confirmPurgeDialog) {
        AlertDialog(
            onDismissRequest = { confirmPurgeDialog = false },
            title = { Text("Purge all AI index data?") },
            text = {
                Text("This clears all transcripts, screenshot/photo OCR text, summaries, embeddings, and Mind Space suggestions so they can be cleanly recreated. Your audio files, screenshots, imported photos, and text notes are NOT deleted.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onPurgeAiIndex()
                        confirmPurgeDialog = false
                    },
                ) {
                    Text("Purge", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmPurgeDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (confirmImportBackupDialog) {
        AlertDialog(
            onDismissRequest = { confirmImportBackupDialog = false },
            title = { Text("Import global backup?") },
            text = {
                Text("Importing a .zip archive will replace your current Timeline entries, voice recordings, imported photos, embeddings, saved chats, and settings with the contents of the backup.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmImportBackupDialog = false
                        onImportBackup()
                    },
                ) {
                    Text("Choose Backup .zip")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmImportBackupDialog = false }) { Text("Cancel") }
            },
        )
    }

    pickingHourTarget?.let { target ->
        val isStart = target == "start"
        val selectedHour = if (isStart) settings.indexingReminderStartHour else settings.indexingReminderEndHour
        AlertDialog(
            onDismissRequest = { pickingHourTarget = null },
            title = { Text(if (isStart) "Reminder Window Start" else "Reminder Window End") },
            text = {
                FlowRow(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    (0..23).forEach { hour ->
                        FilterChip(
                            selected = hour == selectedHour,
                            onClick = {
                                if (isStart) {
                                    onSelectReminderWindow(hour, settings.indexingReminderEndHour)
                                } else {
                                    onSelectReminderWindow(settings.indexingReminderStartHour, hour)
                                }
                                pickingHourTarget = null
                            },
                            label = { Text(IndexingReminderScheduler.formatHourLabel(hour)) },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickingHourTarget = null }) { Text("Close") }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelSlotConfigBlock(
    slot: ModelSlot,
    title: String,
    subtitleHint: String? = null,
    selectedName: String?,
    inspectedInfo: InspectedModelInfo?,
    selectedBackend: AcceleratorBackend,
    defaultBackend: AcceleratorBackend,
    downloadOptions: List<ModelDownloadOption>,
    controlsLocked: Boolean,
    onPickFile: () -> Unit,
    onScanFolder: () -> Unit,
    onClear: () -> Unit,
    onSelectBackend: (AcceleratorBackend) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val isMissingRequiredVision = slot == ModelSlot.EMBEDDING &&
        inspectedInfo != null &&
        inspectedInfo.error == null &&
        !inspectedInfo.supportsVision
    val isModelValid = inspectedInfo != null && inspectedInfo.error == null && !isMissingRequiredVision

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        if (!subtitleHint.isNullOrBlank()) {
            Text(
                text = subtitleHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = when {
                isMissingRequiredVision || inspectedInfo?.error != null ->
                    MaterialTheme.colorScheme.errorContainer
                isModelValid -> MaterialTheme.colorScheme.secondaryContainer
                else -> MaterialTheme.colorScheme.surfaceContainerHighest
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = selectedName ?: "No model file selected",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (inspectedInfo != null) {
                    val details = buildString {
                        append(formatModelSize(inspectedInfo.fileSizeBytes))
                        if (inspectedInfo.error != null) {
                            append(" · Error: ${inspectedInfo.error}")
                        } else if (isMissingRequiredVision) {
                            append(" · Text-only bundle not supported — select a Text + Vision model.")
                        } else {
                            append(" · ${inspectedInfo.modalitiesSummary}")
                            inspectedInfo.embeddingDimension?.let { rawDim ->
                                if (slot == ModelSlot.EMBEDDING && rawDim > EmbeddingRunner.MRL_EMBEDDING_DIM) {
                                    append(" · ${rawDim}d → ${EmbeddingRunner.MRL_EMBEDDING_DIM}d MRL")
                                } else {
                                    append(" · ${rawDim}d")
                                }
                            }
                            if (slot == ModelSlot.EMBEDDING) {
                                append(" · Direct image + text embeddings")
                            }
                        }
                    }
                    Text(
                        text = details,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isMissingRequiredVision || inspectedInfo.error != null) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                } else {
                    Text(
                        text = "Download a ${slot.fileExtension} model below, then pick it from storage.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilledTonalButton(onClick = onPickFile, enabled = !controlsLocked) {
                Icon(
                    painter = painterResource(R.drawable.ic_folder),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Pick ${slot.fileExtension}")
            }
            OutlinedButton(onClick = onScanFolder, enabled = !controlsLocked) {
                Text("Scan Folder")
            }
            if (selectedName != null) {
                TextButton(onClick = onClear, enabled = !controlsLocked) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        // Hardware accelerator toggle: GPU default, CPU & NPU toggles
        Text(
            text = "Accelerator Backend",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AcceleratorBackend.entries.forEach { backend ->
                FilterChip(
                    selected = selectedBackend == backend,
                    enabled = !controlsLocked,
                    onClick = { onSelectBackend(backend) },
                    label = {
                        Text(
                            if (backend == defaultBackend) "${backend.label} (Default)" else backend.label,
                        )
                    },
                )
            }
        }

        // Direct download links on Hugging Face
        Text(
            text = "Download",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            downloadOptions.forEach { opt ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenUrl(opt.url) },
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_download),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = opt.title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = opt.subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { onOpenUrl(opt.repoUrl) },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_open_in_new),
                                contentDescription = "Open Hugging Face repo",
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatModelSize(bytes: Long): String {
    return when {
        bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> "%.0f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
