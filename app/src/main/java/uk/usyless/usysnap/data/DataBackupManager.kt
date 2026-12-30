package uk.usyless.usysnap.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BackupTransferSummary(
    val itemCount: Int,
    val mediaFileCount: Int,
    val chunkCount: Int,
    val savedChatCount: Int,
    val suggestionCount: Int,
)

@Serializable
private data class BackupArchivePayload(
    val formatVersion: Int = 1,
    val exportedAtEpochMs: Long,
    val settings: BackupSettingsDto,
    val items: List<BackupTimelineItemDto>,
    val chunks: List<BackupChunkDto> = emptyList(),
    val suggestions: List<BackupSuggestionDto> = emptyList(),
    val savedChats: List<SavedChat> = emptyList(),
)

@Serializable
private data class BackupSettingsDto(
    val audioSource: AudioSourceOption = AudioSourceOption.UNPROCESSED,
    val sampleRate: SampleRateOption = SampleRateOption.HZ_48000,
    val encoding: AudioEncodingOption = AudioEncodingOption.PCM_FLOAT_32,
    val channelMode: ChannelModeOption = ChannelModeOption.MONO,
    val preferredInputDeviceId: Int? = null,
    val holdThresholdMs: Long = 280L,
    val multiPressWindowMs: Long = 300L,
    val hapticsEnabled: Boolean = true,
    val recordingPopupEnabled: Boolean = true,
    val popupVerticalOffsetDp: Int = 0,
    val alsoSaveTimelineScreenshotsToGallery: Boolean = false,
    val nativeKeyOffConfirmed: Boolean = false,
    val batteryStepSkipped: Boolean = false,
    val gemmaModelPath: String? = null,
    val gemmaModelName: String? = null,
    val gemmaModelSignature: String? = null,
    val gemmaBackend: AcceleratorBackend = AcceleratorBackend.GPU,
    val embeddingModelPath: String? = null,
    val embeddingModelName: String? = null,
    val embeddingModelSignature: String? = null,
    val embeddingBackend: AcceleratorBackend = AcceleratorBackend.GPU,
    val transcriptionLanguage: String = "English",
    val deleteOriginalModelAfterImport: Boolean = false,
    val indexingReminderEnabled: Boolean = true,
    val indexingReminderIntervalHours: Int = 4,
    val indexingReminderStartHour: Int = 12,
    val indexingReminderEndHour: Int = 0,
) {
    fun toAppSettings(): AppSettings = AppSettings(
        audioSource = audioSource,
        sampleRate = sampleRate,
        encoding = encoding,
        channelMode = channelMode,
        preferredInputDeviceId = preferredInputDeviceId,
        holdThresholdMs = holdThresholdMs,
        multiPressWindowMs = multiPressWindowMs,
        hapticsEnabled = hapticsEnabled,
        recordingPopupEnabled = recordingPopupEnabled,
        popupVerticalOffsetDp = popupVerticalOffsetDp,
        alsoSaveTimelineScreenshotsToGallery = alsoSaveTimelineScreenshotsToGallery,
        nativeKeyOffConfirmed = nativeKeyOffConfirmed,
        batteryStepSkipped = batteryStepSkipped,
        gemmaModelPath = gemmaModelPath,
        gemmaModelName = gemmaModelName,
        gemmaModelSignature = gemmaModelSignature,
        gemmaBackend = gemmaBackend,
        embeddingModelPath = embeddingModelPath,
        embeddingModelName = embeddingModelName,
        embeddingModelSignature = embeddingModelSignature,
        embeddingBackend = embeddingBackend,
        transcriptionLanguage = transcriptionLanguage,
        deleteOriginalModelAfterImport = deleteOriginalModelAfterImport,
        indexingReminderEnabled = indexingReminderEnabled,
        indexingReminderIntervalHours = indexingReminderIntervalHours,
        indexingReminderStartHour = indexingReminderStartHour,
        indexingReminderEndHour = indexingReminderEndHour,
    )

    companion object {
        fun from(s: AppSettings): BackupSettingsDto = BackupSettingsDto(
            audioSource = s.audioSource,
            sampleRate = s.sampleRate,
            encoding = s.encoding,
            channelMode = s.channelMode,
            preferredInputDeviceId = s.preferredInputDeviceId,
            holdThresholdMs = s.holdThresholdMs,
            multiPressWindowMs = s.multiPressWindowMs,
            hapticsEnabled = s.hapticsEnabled,
            recordingPopupEnabled = s.recordingPopupEnabled,
            popupVerticalOffsetDp = s.popupVerticalOffsetDp,
            alsoSaveTimelineScreenshotsToGallery = s.alsoSaveTimelineScreenshotsToGallery,
            nativeKeyOffConfirmed = s.nativeKeyOffConfirmed,
            batteryStepSkipped = s.batteryStepSkipped,
            gemmaModelPath = s.gemmaModelPath,
            gemmaModelName = s.gemmaModelName,
            gemmaModelSignature = s.gemmaModelSignature,
            gemmaBackend = s.gemmaBackend,
            embeddingModelPath = s.embeddingModelPath,
            embeddingModelName = s.embeddingModelName,
            embeddingModelSignature = s.embeddingModelSignature,
            embeddingBackend = s.embeddingBackend,
            transcriptionLanguage = s.transcriptionLanguage,
            deleteOriginalModelAfterImport = s.deleteOriginalModelAfterImport,
            indexingReminderEnabled = s.indexingReminderEnabled,
            indexingReminderIntervalHours = s.indexingReminderIntervalHours,
            indexingReminderStartHour = s.indexingReminderStartHour,
            indexingReminderEndHour = s.indexingReminderEndHour,
        )
    }
}

@Serializable
private data class BackupTimelineItemDto(
    val id: String,
    val type: TimelineItemType,
    val title: String,
    val isDefaultTitle: Boolean = true,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long = createdAtEpochMs,
    val audioFileName: String? = null,
    val durationMs: Long = 0L,
    val fileSizeBytes: Long = 0L,
    val audioMeta: AudioMetadata? = null,
    val mediaUri: String? = null,
    val localImageFileName: String? = null,
    val bundledScreenshotFileName: String? = null,
    val thumbFileName: String? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val contentText: String? = null,
    val summary: String? = null,
    val tags: List<String> = emptyList(),
    val signals: ExtractedSignals = ExtractedSignals(),
    val processingStatus: ProcessingStatus = ProcessingStatus.NONE,
    val processingError: String? = null,
    val llmModelSignature: String? = null,
    val embedModelSignature: String? = null,
) {
    fun toDomain(resolvedLocalImageFileName: String?): TimelineItem = TimelineItem(
        id = id,
        type = type,
        title = title,
        isDefaultTitle = isDefaultTitle,
        createdAtEpochMs = createdAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        audioFileName = audioFileName,
        durationMs = durationMs,
        fileSizeBytes = fileSizeBytes,
        audioMeta = audioMeta,
        mediaUri = mediaUri,
        localImageFileName = resolvedLocalImageFileName,
        thumbFileName = thumbFileName,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        contentText = contentText,
        summary = summary,
        tags = tags,
        signals = signals,
        processingStatus = processingStatus,
        processingError = processingError,
        llmModelSignature = llmModelSignature,
        embedModelSignature = embedModelSignature,
    )

    companion object {
        fun from(item: TimelineItem, bundledScreenshotFileName: String?): BackupTimelineItemDto =
            BackupTimelineItemDto(
                id = item.id,
                type = item.type,
                title = item.title,
                isDefaultTitle = item.isDefaultTitle,
                createdAtEpochMs = item.createdAtEpochMs,
                updatedAtEpochMs = item.updatedAtEpochMs,
                audioFileName = item.audioFileName,
                durationMs = item.durationMs,
                fileSizeBytes = item.fileSizeBytes,
                audioMeta = item.audioMeta,
                mediaUri = item.mediaUri,
                localImageFileName = item.localImageFileName,
                bundledScreenshotFileName = bundledScreenshotFileName,
                thumbFileName = item.thumbFileName,
                imageWidth = item.imageWidth,
                imageHeight = item.imageHeight,
                contentText = item.contentText,
                summary = item.summary,
                tags = item.tags,
                signals = item.signals,
                processingStatus = item.processingStatus,
                processingError = item.processingError,
                llmModelSignature = item.llmModelSignature,
                embedModelSignature = item.embedModelSignature,
            )
    }
}

@Serializable
private data class BackupChunkDto(
    val itemId: String,
    val chunkIndex: Int,
    val chunkText: String,
    val embeddingBase64: String,
    val modelSignature: String,
)

@Serializable
private data class BackupSuggestionDto(
    val id: String,
    val category: SuggestionCategory,
    val title: String,
    val detail: String,
    val timeHint: String? = null,
    val locationHint: String? = null,
    val sourceItemIds: List<String> = emptyList(),
    val createdAtEpochMs: Long,
    val dismissed: Boolean = false,
    val dismissedAtEpochMs: Long? = null,
) {
    fun toDomain(): TimelineSuggestion = TimelineSuggestion(
        id = id,
        category = category,
        title = title,
        detail = detail,
        timeHint = timeHint,
        locationHint = locationHint,
        sourceItemIds = sourceItemIds,
        createdAtEpochMs = createdAtEpochMs,
        dismissed = dismissed,
        dismissedAtEpochMs = dismissedAtEpochMs,
    )

    companion object {
        fun from(s: TimelineSuggestion): BackupSuggestionDto = BackupSuggestionDto(
            id = s.id,
            category = s.category,
            title = s.title,
            detail = s.detail,
            timeHint = s.timeHint,
            locationHint = s.locationHint,
            sourceItemIds = s.sourceItemIds,
            createdAtEpochMs = s.createdAtEpochMs,
            dismissed = s.dismissed,
            dismissedAtEpochMs = s.dismissedAtEpochMs,
        )
    }
}

/**
 * 100% offline global backup & restore manager for UsySnap.
 *
 * Exports and restores all timeline entries, voice recordings, imported photos, screenshots,
 * thumbnails, AI transcripts/summaries/signals, binary Float32 embeddings, Mind Space suggestions,
 * saved chats, and app preferences in a single portable `.zip` archive (excluding multi-GB
 * `.litertlm` model weights).
 */
class DataBackupManager(
    private val context: Context,
    private val timelineRepository: TimelineRepository,
    private val settingsRepository: SettingsRepository,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun exportToUri(
        destinationUri: Uri,
        onProgress: (String) -> Unit = {},
    ): BackupTransferSummary = withContext(Dispatchers.IO) {
        onProgress("Collecting timeline data & settings…")
        val settings = settingsRepository.current()
        val snapshot = timelineRepository.snapshotAllForExport()

        val rawOut = context.contentResolver.openOutputStream(destinationUri)
            ?: error("Could not open backup destination for writing.")

        var mediaFileCount = 0
        val bundledScreenshots = HashMap<String, String>()
        val writtenEntries = HashSet<String>()

        ZipOutputStream(BufferedOutputStream(rawOut)).use { zos ->
            // 1. Copy voice recordings, imported photos, thumbnails, and readable MediaStore screenshots
            snapshot.items.forEachIndexed { index, item ->
                if (index % 5 == 0) {
                    onProgress("Packing media (${index + 1}/${snapshot.items.size})…")
                }

                item.audioFileName?.let { name ->
                    val file = File(timelineRepository.recordingsDir, name)
                    val entryPath = "$DIR_RECORDINGS/$name"
                    if (file.exists() && writtenEntries.add(entryPath)) {
                        writeFileEntry(zos, entryPath, file)
                        mediaFileCount += 1
                    }
                }

                item.localImageFileName?.let { name ->
                    val file = File(timelineRepository.photosDir, name)
                    val entryPath = "$DIR_PHOTOS/$name"
                    if (file.exists() && writtenEntries.add(entryPath)) {
                        writeFileEntry(zos, entryPath, file)
                        mediaFileCount += 1
                    }
                }

                item.thumbFileName?.let { name ->
                    val file = File(timelineRepository.thumbsDir, name)
                    val entryPath = "$DIR_THUMBS/$name"
                    if (file.exists() && writtenEntries.add(entryPath)) {
                        writeFileEntry(zos, entryPath, file)
                        mediaFileCount += 1
                    }
                }

                // Bundle a portable copy of MediaStore screenshots so restore works even on a fresh/wiped device
                if (item.isScreenshot && item.localImageFileName.isNullOrBlank() && !item.mediaUri.isNullOrBlank()) {
                    val uri = runCatching { Uri.parse(item.mediaUri) }.getOrNull()
                    if (uri != null) {
                        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty().lowercase()
                        val ext = when {
                            mime.contains("png") -> "png"
                            mime.contains("webp") -> "webp"
                            mime.contains("heic") -> "heic"
                            else -> "jpg"
                        }
                        val shotName = "shot_${item.id.take(12)}.$ext"
                        val entryPath = "$DIR_SCREENSHOTS/$shotName"
                        val copied = runCatching {
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                if (writtenEntries.add(entryPath)) {
                                    zos.putNextEntry(ZipEntry(entryPath))
                                    input.copyTo(zos)
                                    zos.closeEntry()
                                    true
                                } else {
                                    false
                                }
                            } ?: false
                        }.getOrDefault(false)
                        if (copied) {
                            bundledScreenshots[item.id] = shotName
                            mediaFileCount += 1
                        }
                    }
                }
            }

            // 2. Write structured manifest + database + embeddings JSON
            onProgress("Writing timeline index & settings…")
            val encoder = Base64.getEncoder()
            val payload = BackupArchivePayload(
                formatVersion = BACKUP_FORMAT_VERSION,
                exportedAtEpochMs = System.currentTimeMillis(),
                settings = BackupSettingsDto.from(settings),
                items = snapshot.items.map { item ->
                    BackupTimelineItemDto.from(item, bundledScreenshots[item.id])
                },
                chunks = snapshot.chunks.map { chunk ->
                    BackupChunkDto(
                        itemId = chunk.itemId,
                        chunkIndex = chunk.chunkIndex,
                        chunkText = chunk.chunkText,
                        embeddingBase64 = encoder.encodeToString(TimelineDatabase.encodeFloatArray(chunk.embedding)),
                        modelSignature = chunk.modelSignature,
                    )
                },
                suggestions = snapshot.suggestions.map { BackupSuggestionDto.from(it) },
                savedChats = snapshot.savedChats,
            )

            val manifestBytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry(BACKUP_MANIFEST_NAME))
            zos.write(manifestBytes)
            zos.closeEntry()
        }

        BackupTransferSummary(
            itemCount = snapshot.items.size,
            mediaFileCount = mediaFileCount,
            chunkCount = snapshot.chunks.size,
            savedChatCount = snapshot.savedChats.size,
            suggestionCount = snapshot.suggestions.size,
        )
    }

    suspend fun importFromUri(
        sourceUri: Uri,
        onProgress: (String) -> Unit = {},
    ): BackupTransferSummary = withContext(Dispatchers.IO) {
        val rawIn = context.contentResolver.openInputStream(sourceUri)
            ?: error("Could not open selected backup archive.")

        val stagingRoot = File(context.cacheDir, "backup_restore_${System.currentTimeMillis()}").apply { mkdirs() }
        val stagedRecordings = File(stagingRoot, DIR_RECORDINGS).apply { mkdirs() }
        val stagedPhotos = File(stagingRoot, DIR_PHOTOS).apply { mkdirs() }
        val stagedThumbs = File(stagingRoot, DIR_THUMBS).apply { mkdirs() }
        val stagedScreenshots = File(stagingRoot, DIR_SCREENSHOTS).apply { mkdirs() }

        try {
            var manifestJson: String? = null
            var extractedFiles = 0

            onProgress("Reading backup archive…")
            ZipInputStream(BufferedInputStream(rawIn)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) {
                        zis.closeEntry()
                        continue
                    }
                    val name = entry.name.trimStart('/')
                    if (name.contains("..")) {
                        zis.closeEntry()
                        continue
                    }

                    when {
                        name == BACKUP_MANIFEST_NAME -> {
                            manifestJson = zis.readBytes().toString(Charsets.UTF_8)
                        }

                        name.startsWith("$DIR_RECORDINGS/") -> {
                            val fileName = File(name).name
                            if (fileName.isNotBlank()) {
                                extractToFile(zis, File(stagedRecordings, fileName))
                                extractedFiles += 1
                            }
                        }

                        name.startsWith("$DIR_PHOTOS/") -> {
                            val fileName = File(name).name
                            if (fileName.isNotBlank()) {
                                extractToFile(zis, File(stagedPhotos, fileName))
                                extractedFiles += 1
                            }
                        }

                        name.startsWith("$DIR_THUMBS/") -> {
                            val fileName = File(name).name
                            if (fileName.isNotBlank()) {
                                extractToFile(zis, File(stagedThumbs, fileName))
                                extractedFiles += 1
                            }
                        }

                        name.startsWith("$DIR_SCREENSHOTS/") -> {
                            val fileName = File(name).name
                            if (fileName.isNotBlank()) {
                                extractToFile(zis, File(stagedScreenshots, fileName))
                                extractedFiles += 1
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }

            val rawManifest = manifestJson
                ?: error("Not a valid UsySnap backup archive (missing $BACKUP_MANIFEST_NAME).")
            val payload = runCatching {
                json.decodeFromString<BackupArchivePayload>(rawManifest)
            }.getOrElse { err ->
                error("Backup manifest could not be parsed: ${err.message}")
            }

            // Prepare all media inside stagingRoot BEFORE modifying SQLite or touching live
            // directories so a failed DB restore never destroys existing user media.
            // For screenshots whose original MediaStore URI isn't readable on this device, promote
            // the bundled screenshot copy into stagedPhotos so the image remains intact & searchable.
            onProgress("Preparing staged media…")
            val restoredItems = payload.items.map { dto ->
                var resolvedLocalImage = dto.localImageFileName?.takeIf {
                    File(stagedPhotos, it).exists()
                }
                if (dto.type == TimelineItemType.SCREENSHOT && resolvedLocalImage == null) {
                    val mediaReadable = !dto.mediaUri.isNullOrBlank() && runCatching {
                        context.contentResolver.openAssetFileDescriptor(Uri.parse(dto.mediaUri), "r")?.use { true }
                            ?: false
                    }.getOrDefault(false)

                    val bundledName = dto.bundledScreenshotFileName
                    if (!mediaReadable && !bundledName.isNullOrBlank()) {
                        val bundledFile = File(stagedScreenshots, bundledName)
                        if (bundledFile.exists()) {
                            val targetFile = File(stagedPhotos, bundledName)
                            if (!bundledFile.renameTo(targetFile)) {
                                bundledFile.copyTo(targetFile, overwrite = true)
                            }
                            resolvedLocalImage = bundledName
                        }
                    }
                }
                dto.toDomain(resolvedLocalImage)
            }

            onProgress("Restoring timeline index & embeddings…")
            val decoder = Base64.getDecoder()
            val restoredChunks = payload.chunks.mapNotNull { chunkDto ->
                val vec = runCatching {
                    TimelineDatabase.decodeFloatArray(decoder.decode(chunkDto.embeddingBase64))
                }.getOrNull() ?: return@mapNotNull null
                if (vec.isEmpty()) return@mapNotNull null
                TimelineChunk(
                    itemId = chunkDto.itemId,
                    chunkIndex = chunkDto.chunkIndex,
                    chunkText = chunkDto.chunkText,
                    embedding = vec,
                    modelSignature = chunkDto.modelSignature,
                )
            }

            val restoredSuggestions = payload.suggestions.map { it.toDomain() }

            // Restore SQLite inside an atomic transaction first; only swap live media directories
            // once the database commit succeeds (and before publishing the new StateFlows to UI).
            timelineRepository.replaceAllFromBackup(
                items = restoredItems,
                chunks = restoredChunks,
                suggestions = restoredSuggestions,
                savedChats = payload.savedChats,
                beforePublish = {
                    onProgress("Restoring media files…")
                    swapMediaDirectoriesAtomically(
                        listOf(
                            stagedRecordings to timelineRepository.recordingsDir,
                            stagedPhotos to timelineRepository.photosDir,
                            stagedThumbs to timelineRepository.thumbsDir,
                        ),
                    )
                },
            )

            onProgress("Restoring preferences…")
            settingsRepository.applyRestoredSettings(payload.settings.toAppSettings())

            BackupTransferSummary(
                itemCount = restoredItems.size,
                mediaFileCount = extractedFiles,
                chunkCount = restoredChunks.size,
                savedChatCount = payload.savedChats.size,
                suggestionCount = restoredSuggestions.size,
            )
        } finally {
            stagingRoot.deleteRecursively()
        }
    }

    private fun writeFileEntry(zos: ZipOutputStream, entryName: String, file: File) {
        zos.putNextEntry(ZipEntry(entryName))
        file.inputStream().use { input ->
            input.copyTo(zos)
        }
        zos.closeEntry()
    }

    private fun extractToFile(zis: ZipInputStream, target: File) {
        target.outputStream().use { out ->
            zis.copyTo(out)
        }
    }

    private fun swapMediaDirectoriesAtomically(pairs: List<Pair<File, File>>) {
        val stamp = System.currentTimeMillis()
        val swapped = ArrayList<Triple<File, File?, Boolean>>(pairs.size)
        try {
            for ((index, pair) in pairs.withIndex()) {
                val (stagedDir, targetDir) = pair
                val parent = targetDir.parentFile ?: error("Missing parent directory for ${targetDir.path}")
                parent.mkdirs()
                val backupDir = File(parent, "${targetDir.name}.backup_${stamp}_$index")
                if (backupDir.exists()) backupDir.deleteRecursively()

                val hadExisting = targetDir.exists()
                if (hadExisting && !targetDir.renameTo(backupDir)) {
                    error("Could not stage backup of existing directory ${targetDir.name}")
                }
                swapped.add(Triple(targetDir, if (hadExisting) backupDir else null, hadExisting))

                if (!stagedDir.renameTo(targetDir)) {
                    targetDir.mkdirs()
                    stagedDir.listFiles()?.forEach { src ->
                        if (src.isFile) {
                            src.copyTo(File(targetDir, src.name), overwrite = true)
                        }
                    }
                }
                targetDir.mkdirs()
            }
            swapped.forEach { (_, backupDir, _) ->
                backupDir?.deleteRecursively()
            }
        } catch (t: Throwable) {
            for ((targetDir, backupDir, hadExisting) in swapped.asReversed()) {
                try {
                    if (targetDir.exists()) targetDir.deleteRecursively()
                    if (hadExisting && backupDir != null && backupDir.exists()) {
                        if (!backupDir.renameTo(targetDir)) {
                            targetDir.mkdirs()
                            backupDir.copyRecursively(targetDir, overwrite = true)
                            backupDir.deleteRecursively()
                        }
                    } else {
                        targetDir.mkdirs()
                    }
                } catch (_: Throwable) {}
            }
            throw t
        }
    }

    companion object {
        private const val BACKUP_FORMAT_VERSION = 1
        private const val BACKUP_MANIFEST_NAME = "backup.json"
        private const val DIR_RECORDINGS = "recordings"
        private const val DIR_PHOTOS = "photos"
        private const val DIR_THUMBS = "thumbs"
        private const val DIR_SCREENSHOTS = "screenshots"
    }
}
