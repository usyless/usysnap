package uk.usyless.usysnap.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.usyless.usysnap.ui.ThumbnailLoader
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Unified local timeline repository storing both Snap Key voice notes and Snap Key screenshots
 * in SQLite (+ FTS5 + binary vector chunks) with internal thumbnail caching.
 */
class TimelineRepository(
    private val context: Context,
    private val database: TimelineDatabase,
) {
    private val mutex = Mutex()

    private val _items = MutableStateFlow<List<TimelineItem>>(emptyList())
    val items: StateFlow<List<TimelineItem>> = _items.asStateFlow()

    private val _hasLoaded = MutableStateFlow(false)
    val hasLoaded: StateFlow<Boolean> = _hasLoaded.asStateFlow()

    private val _suggestions = MutableStateFlow<List<TimelineSuggestion>>(emptyList())
    val suggestions: StateFlow<List<TimelineSuggestion>> = _suggestions.asStateFlow()

    private val _hiddenSuggestions = MutableStateFlow<List<TimelineSuggestion>>(emptyList())
    val hiddenSuggestions: StateFlow<List<TimelineSuggestion>> = _hiddenSuggestions.asStateFlow()

    private val _savedChats = MutableStateFlow<List<SavedChat>>(emptyList())
    val savedChats: StateFlow<List<SavedChat>> = _savedChats.asStateFlow()

    val recordingsDir: File
        get() = File(context.filesDir, "recordings")

    val photosDir: File
        get() = File(context.filesDir, "photos")

    val thumbsDir: File
        get() = File(context.filesDir, "thumbs")

    private fun ensureRecordingsDir(): File = recordingsDir.apply { if (!exists()) mkdirs() }
    private fun ensurePhotosDir(): File = photosDir.apply { if (!exists()) mkdirs() }
    private fun ensureThumbsDir(): File = thumbsDir.apply { if (!exists()) mkdirs() }

    suspend fun load(
        recoverInterrupted: Boolean = false,
        pruneDeletedMedia: Boolean = true,
        pruneExpiredSuggestions: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureRecordingsDir()
            ensurePhotosDir()
            ensureThumbsDir()
            if (recoverInterrupted) {
                database.recoverInterruptedProcessing()
            }
            if (pruneExpiredSuggestions) {
                database.pruneExpiredSuggestions()
            }
            val loaded = database.getAllItems()
            if (!pruneDeletedMedia) {
                _items.value = loaded
                _suggestions.value = database.getActiveSuggestions()
                _hiddenSuggestions.value = database.getHiddenSuggestions()
                _savedChats.value = database.getAllSavedChats()
                _hasLoaded.value = true
                return@withLock
            }

            val removedIds = ArrayList<String>()
            val surviving = ArrayList<TimelineItem>(loaded.size)

            // 1. Prune voice notes, imported photos, or internal-only screenshots whose files were removed
            for (item in loaded) {
                if (item.isVoiceNote) {
                    val fileName = item.audioFileName
                    if (fileName == null || !File(recordingsDir, fileName).exists()) {
                        removedIds.add(item.id)
                        continue
                    }
                } else if (item.isPhoto || (item.isScreenshot && !item.localImageFileName.isNullOrBlank() && item.mediaUri.isNullOrBlank())) {
                    val fileName = item.localImageFileName
                    if (fileName == null || !File(photosDir, fileName).exists()) {
                        item.thumbFileName?.let { File(thumbsDir, it).delete() }
                        ThumbnailLoader.evict(item.id)
                        removedIds.add(item.id)
                        continue
                    }
                }
                surviving.add(item)
            }

            // 2. Prune screenshots deleted or moved to system Recycling Bin in MediaStore
            val missingShotIds = findDeletedScreenshotIds(surviving)
            val valid = if (missingShotIds.isEmpty()) {
                surviving
            } else {
                val filtered = ArrayList<TimelineItem>(surviving.size)
                for (item in surviving) {
                    if (item.id in missingShotIds) {
                        item.thumbFileName?.let { File(thumbsDir, it).delete() }
                        ThumbnailLoader.evict(item.id)
                        removedIds.add(item.id)
                    } else {
                        filtered.add(item)
                    }
                }
                filtered
            }

            if (removedIds.isNotEmpty()) {
                database.deleteItems(removedIds)
            }

            _items.value = valid
            _suggestions.value = database.getActiveSuggestions()
            _hiddenSuggestions.value = database.getHiddenSuggestions()
            _savedChats.value = database.getAllSavedChats()
            _hasLoaded.value = true
        }
    }

    /**
     * Performs a fast batched MediaStore lookup (typically < 3 ms) to detect screenshots that
     * were deleted or trashed outside UsySnap. Never prunes if `READ_MEDIA_IMAGES` is missing
     * or if the MediaStore query fails.
     */
    private fun findDeletedScreenshotIds(items: List<TimelineItem>): Set<String> {
        if (context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptySet()
        }

        val mediaEntries = ArrayList<Pair<TimelineItem, Long>>()
        for (item in items) {
            if (!item.isScreenshot) continue
            // If this screenshot was restored from a backup with a local copy, don't prune it if MediaStore lacks the old ID
            if (!item.localImageFileName.isNullOrBlank() && File(photosDir, item.localImageFileName).exists()) {
                continue
            }
            val uriStr = item.mediaUri ?: continue
            val mediaId = runCatching {
                val uri = Uri.parse(uriStr)
                if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) {
                    ContentUris.parseId(uri)
                } else {
                    -1L
                }
            }.getOrDefault(-1L)
            if (mediaId >= 0L) {
                mediaEntries.add(item to mediaId)
            }
        }
        if (mediaEntries.isEmpty()) return emptySet()

        val liveMediaIds = HashSet<Long>(mediaEntries.size)
        val distinctIds = mediaEntries.map { it.second }.distinct()

        for (batch in distinctIds.chunked(MEDIASTORE_BATCH_SIZE)) {
            val placeholders = batch.joinToString(",") { "?" }
            val selection = "${MediaStore.Images.Media._ID} IN ($placeholders)"
            val args = Array(batch.size) { idx -> batch[idx].toString() }
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.IS_TRASHED,
            )
            val queriedOk = runCatching {
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    null,
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val trashedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.IS_TRASHED)
                    while (cursor.moveToNext()) {
                        if (cursor.getInt(trashedCol) == 0) {
                            liveMediaIds.add(cursor.getLong(idCol))
                        }
                    }
                    true
                } ?: false
            }.getOrDefault(false)

            // Abort pruning if MediaStore is temporarily unavailable to avoid false deletions
            if (!queriedOk) return emptySet()
        }

        val missingIds = HashSet<String>()
        for ((item, mediaId) in mediaEntries) {
            if (mediaId !in liveMediaIds) {
                missingIds.add(item.id)
            }
        }
        return missingIds
    }

    fun createRecordingFile(fileName: String): File = File(ensureRecordingsDir(), fileName)

    fun audioFileFor(item: TimelineItem): File? {
        val name = item.audioFileName ?: return null
        return File(recordingsDir, name)
    }

    fun localImageFileFor(item: TimelineItem): File? {
        val name = item.localImageFileName ?: return null
        val file = File(photosDir, name)
        return if (file.exists()) file else null
    }

    fun thumbFileFor(item: TimelineItem): File? {
        val name = item.thumbFileName ?: return null
        val file = File(thumbsDir, name)
        return if (file.exists()) file else null
    }

    /**
     * Pure in-memory path builders (zero disk `exists()` / `mkdirs()` I/O) safe to call from
     * Compose UI recomposition. Consumers ([ThumbnailLoader]) verify file existence on `Dispatchers.IO`.
     */
    fun localImageFilePathFor(item: TimelineItem): File? {
        val name = item.localImageFileName?.takeIf { it.isNotBlank() } ?: return null
        return File(photosDir, name)
    }

    fun thumbFilePathFor(item: TimelineItem): File? {
        val name = item.thumbFileName?.takeIf { it.isNotBlank() } ?: return null
        return File(thumbsDir, name)
    }

    fun shareUriFor(item: TimelineItem): Uri? {
        return when (item.type) {
            TimelineItemType.VOICE_NOTE -> {
                val file = audioFileFor(item)?.takeIf { it.exists() } ?: return null
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }

            TimelineItemType.PHOTO -> {
                val file = localImageFileFor(item) ?: thumbFileFor(item) ?: return null
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }

            TimelineItemType.SCREENSHOT -> {
                localImageFileFor(item)?.let {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
                } ?: item.mediaUri?.let { Uri.parse(it) }
                    ?: thumbFileFor(item)?.let {
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
                    }
            }

            TimelineItemType.TEXT_NOTE -> null
        }
    }

    suspend fun addVoiceNote(note: VoiceNote): TimelineItem = withContext(Dispatchers.IO) {
        val item = TimelineItem(
            id = note.id,
            type = TimelineItemType.VOICE_NOTE,
            title = note.title,
            isDefaultTitle = true,
            createdAtEpochMs = note.createdAtEpochMs,
            updatedAtEpochMs = note.createdAtEpochMs,
            audioFileName = note.fileName,
            durationMs = note.durationMs,
            fileSizeBytes = note.fileSizeBytes,
            audioMeta = AudioMetadata(
                audioSource = note.audioSource,
                sampleRateHz = note.sampleRateHz,
                channelCount = note.channelCount,
                encoding = note.encoding,
                waveformPeaks = note.waveformPeaks,
            ),
            contentText = note.transcript,
            summary = note.summary,
            tags = note.tags,
            processingStatus = ProcessingStatus.NONE,
        )
        mutex.withLock {
            database.upsertItem(item)
            insertItemInMemoryLocked(item)
        }
        item
    }

    suspend fun addScreenshot(
        mediaUri: Uri,
        takenAtEpochMs: Long,
        fileSizeBytes: Long,
        width: Int,
        height: Int,
        thumbnailBytes: ByteArray?,
    ): TimelineItem? = withContext(Dispatchers.IO) {
        val uriString = mediaUri.toString()
        mutex.withLock {
            if (database.hasMediaUri(uriString)) return@withLock null
            val id = UUID.randomUUID().toString()
            var thumbName: String? = null
            if (thumbnailBytes != null && thumbnailBytes.isNotEmpty()) {
                val fileName = "thumb_${id.take(12)}.webp"
                val outFile = File(ensureThumbsDir(), fileName)
                try {
                    outFile.writeBytes(thumbnailBytes)
                    thumbName = fileName
                } catch (_: Exception) {}
            }
            val stamp = TITLE_STAMP_FORMAT.format(
                Instant.ofEpochMilli(takenAtEpochMs).atZone(ZoneId.systemDefault()),
            )
            val item = TimelineItem(
                id = id,
                type = TimelineItemType.SCREENSHOT,
                title = "Screenshot · $stamp",
                isDefaultTitle = true,
                createdAtEpochMs = takenAtEpochMs,
                updatedAtEpochMs = takenAtEpochMs,
                fileSizeBytes = fileSizeBytes,
                mediaUri = uriString,
                thumbFileName = thumbName,
                imageWidth = width,
                imageHeight = height,
                processingStatus = ProcessingStatus.NONE,
            )
            database.upsertItem(item)
            insertItemInMemoryLocked(item)
            item
        }
    }

    /**
     * Stores a lossless PNG screenshot privately inside UsySnap's internal Timeline storage
     * (`files/photos/`) without writing a copy to shared system `Pictures/Screenshots/`.
     */
    suspend fun addInternalScreenshot(
        pngBytes: ByteArray,
        takenAtEpochMs: Long,
        width: Int,
        height: Int,
        thumbnailBytes: ByteArray?,
    ): TimelineItem? = withContext(Dispatchers.IO) {
        if (pngBytes.isEmpty()) return@withContext null
        val id = UUID.randomUUID().toString()
        val shotFileName = "shot_${id.take(12)}.png"
        val shotFile = File(ensurePhotosDir(), shotFileName)
        val writtenOk = runCatching {
            shotFile.writeBytes(pngBytes)
            shotFile.exists() && shotFile.length() > 0L
        }.getOrDefault(false)
        if (!writtenOk) {
            shotFile.delete()
            return@withContext null
        }

        var thumbName: String? = null
        if (thumbnailBytes != null && thumbnailBytes.isNotEmpty()) {
            val fileName = "thumb_${id.take(12)}.webp"
            val outFile = File(ensureThumbsDir(), fileName)
            try {
                outFile.writeBytes(thumbnailBytes)
                thumbName = fileName
            } catch (_: Exception) {}
        }

        val stamp = TITLE_STAMP_FORMAT.format(
            Instant.ofEpochMilli(takenAtEpochMs).atZone(ZoneId.systemDefault()),
        )
        val item = TimelineItem(
            id = id,
            type = TimelineItemType.SCREENSHOT,
            title = "Screenshot · $stamp",
            isDefaultTitle = true,
            createdAtEpochMs = takenAtEpochMs,
            updatedAtEpochMs = takenAtEpochMs,
            fileSizeBytes = pngBytes.size.toLong(),
            mediaUri = null,
            localImageFileName = shotFileName,
            thumbFileName = thumbName,
            imageWidth = width,
            imageHeight = height,
            processingStatus = ProcessingStatus.NONE,
        )
        mutex.withLock {
            database.upsertItem(item)
            insertItemInMemoryLocked(item)
        }
        item
    }

    /**
     * Imports one or more gallery photos picked via Android's Photo Picker into app-owned
     * internal storage (`files/photos/`) with WebP thumbnails so they remain accessible to `:ai`
     * across reboots and are included cleanly in global backups.
     */
    suspend fun addImportedPhotos(uris: List<Uri>): List<TimelineItem> = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext emptyList()
        val imported = ArrayList<TimelineItem>(uris.size)
        val baseNow = System.currentTimeMillis()

        uris.forEachIndexed { idx, uri ->
            val id = UUID.randomUUID().toString()
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty().lowercase()
            val ext = when {
                mime.contains("png") -> "png"
                mime.contains("webp") -> "webp"
                mime.contains("heic") || mime.contains("heif") -> "heic"
                else -> "jpg"
            }
            val photoFileName = "photo_${id.take(12)}.$ext"
            val outFile = File(ensurePhotosDir(), photoFileName)

            val copiedOk = runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                    true
                } ?: false
            }.getOrDefault(false)

            if (!copiedOk || !outFile.exists() || outFile.length() <= 0L) {
                outFile.delete()
                return@forEachIndexed
            }

            var width = 0
            var height = 0
            var thumbName: String? = null
            try {
                val source = ImageDecoder.createSource(outFile)
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    width = info.size.width
                    height = info.size.height
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = maxOf(width, height)
                    if (longest > MAX_THUMB_EDGE_PX) {
                        val scale = MAX_THUMB_EDGE_PX.toFloat() / longest.toFloat()
                        decoder.setTargetSize(
                            (width * scale).toInt().coerceAtLeast(1),
                            (height * scale).toInt().coerceAtLeast(1),
                        )
                    }
                }
                try {
                    val bytes = ByteArrayOutputStream().use { bos ->
                        bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, bos)
                        bos.toByteArray()
                    }
                    if (bytes.isNotEmpty()) {
                        val tName = "thumb_${id.take(12)}.webp"
                        File(ensureThumbsDir(), tName).writeBytes(bytes)
                        thumbName = tName
                    }
                } finally {
                    bitmap.recycle()
                }
            } catch (_: Exception) {}

            val createdAt = baseNow + idx
            val stamp = TITLE_STAMP_FORMAT.format(
                Instant.ofEpochMilli(createdAt).atZone(ZoneId.systemDefault()),
            )
            val item = TimelineItem(
                id = id,
                type = TimelineItemType.PHOTO,
                title = "Photo · $stamp",
                isDefaultTitle = true,
                createdAtEpochMs = createdAt,
                updatedAtEpochMs = createdAt,
                fileSizeBytes = outFile.length(),
                localImageFileName = photoFileName,
                thumbFileName = thumbName,
                imageWidth = width,
                imageHeight = height,
                processingStatus = ProcessingStatus.NONE,
            )
            mutex.withLock {
                database.upsertItem(item)
                insertItemInMemoryLocked(item)
            }
            imported.add(item)
        }
        imported
    }

    /**
     * Adds a user-written text message into the Timeline as an unindexed [TimelineItemType.TEXT_NOTE].
     * On manual Index, Gemma 4 generates a concise title (if default), summary, tags, and signals,
     * and EmbeddingGemma 2 embeds the message for semantic search.
     */
    suspend fun addTextNote(
        title: String?,
        body: String,
    ): TimelineItem? = withContext(Dispatchers.IO) {
        val trimmedBody = body.trim()
        if (trimmedBody.isEmpty()) return@withContext null
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val trimmedTitle = title?.trim().orEmpty()
        val isDefault = trimmedTitle.isEmpty()
        val stamp = TITLE_STAMP_FORMAT.format(
            Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()),
        )
        val item = TimelineItem(
            id = id,
            type = TimelineItemType.TEXT_NOTE,
            title = if (isDefault) "Note · $stamp" else trimmedTitle,
            isDefaultTitle = isDefault,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
            fileSizeBytes = trimmedBody.toByteArray(Charsets.UTF_8).size.toLong(),
            contentText = trimmedBody,
            processingStatus = ProcessingStatus.NONE,
        )
        mutex.withLock {
            database.upsertItem(item)
            insertItemInMemoryLocked(item)
        }
        item
    }

    suspend fun renameItem(id: String, newTitle: String) = withContext(Dispatchers.IO) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return@withContext
        mutex.withLock {
            database.renameItem(id, trimmed)
            val now = System.currentTimeMillis()
            updateItemInMemoryLocked(id) { existing ->
                existing.copy(title = trimmed, isDefaultTitle = false, updatedAtEpochMs = now)
            }
        }
    }

    /**
     * Deletes a voice note (and its internal audio file), or removes a screenshot from the
     * timeline while keeping the original file in shared storage untouched.
     */
    suspend fun removeFromTimeline(id: String, deleteInternalAudio: Boolean = true) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = database.getItemById(id)
            if (target != null) {
                if (deleteInternalAudio && target.isVoiceNote) {
                    target.audioFileName?.let { File(recordingsDir, it).delete() }
                }
                target.localImageFileName?.let { File(photosDir, it).delete() }
                target.thumbFileName?.let { File(thumbsDir, it).delete() }
                database.deleteItem(id)
                _items.value = _items.value.filterNot { it.id == id }
                _suggestions.value = database.getActiveSuggestions()
                _hiddenSuggestions.value = database.getHiddenSuggestions()
            }
        }
    }

    suspend fun updateProcessingStatus(
        id: String,
        status: ProcessingStatus,
        error: String? = null,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.updateProcessingStatus(id, status, error)
            val now = System.currentTimeMillis()
            updateItemInMemoryLocked(id) { existing ->
                existing.copy(processingStatus = status, processingError = error, updatedAtEpochMs = now)
            }
        }
    }

    suspend fun saveVoiceTranscript(
        id: String,
        transcript: String,
        asrModelSignature: String,
        status: ProcessingStatus,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.saveVoiceTranscript(
                id = id,
                transcript = transcript,
                asrModelSignature = asrModelSignature,
                status = status,
            )
            val now = System.currentTimeMillis()
            updateItemInMemoryLocked(id) { existing ->
                existing.copy(
                    contentText = transcript,
                    asrModelSignature = asrModelSignature,
                    processingStatus = status,
                    processingError = null,
                    updatedAtEpochMs = now,
                )
            }
        }
    }

    suspend fun saveLlmExtraction(
        id: String,
        newTitle: String?,
        contentText: String,
        summary: String?,
        tags: List<String>,
        signals: ExtractedSignals,
        llmModelSignature: String,
        status: ProcessingStatus,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.saveLlmExtraction(
                id = id,
                newTitle = newTitle,
                contentText = contentText,
                summary = summary,
                tags = tags,
                signals = signals,
                llmModelSignature = llmModelSignature,
                status = status,
            )
            val now = System.currentTimeMillis()
            updateItemInMemoryLocked(id) { existing ->
                val resolvedTitle = if (existing.isDefaultTitle && !newTitle.isNullOrBlank()) {
                    newTitle.trim()
                } else {
                    existing.title
                }
                existing.copy(
                    title = resolvedTitle,
                    contentText = contentText,
                    summary = summary,
                    tags = tags,
                    signals = signals,
                    llmModelSignature = llmModelSignature,
                    processingStatus = status,
                    processingError = null,
                    updatedAtEpochMs = now,
                )
            }
        }
    }

    suspend fun saveChunksAndMarkIndexed(
        itemId: String,
        chunks: List<TimelineChunk>,
        embedModelSignature: String,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.replaceChunksForItem(itemId, chunks, embedModelSignature)
            val now = System.currentTimeMillis()
            updateItemInMemoryLocked(itemId) { existing ->
                existing.copy(
                    embedModelSignature = embedModelSignature,
                    processingStatus = ProcessingStatus.COMPLETED,
                    processingError = null,
                    updatedAtEpochMs = now,
                )
            }
        }
    }

    suspend fun loadAllChunksForExport(): List<TimelineChunk> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                database.loadAllChunksFull()
            }
        }

    suspend fun snapshotAllForExport(): ExportSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock {
            ExportSnapshot(
                items = database.getAllItems(),
                chunks = database.loadAllChunksFull(),
                suggestions = database.getAllSuggestions(),
                savedChats = database.getAllSavedChats(),
            )
        }
    }

    suspend fun replaceAllFromBackup(
        items: List<TimelineItem>,
        chunks: List<TimelineChunk>,
        suggestions: List<TimelineSuggestion>,
        savedChats: List<SavedChat>,
        beforeCommit: (() -> Unit)? = null,
        onCommitRollback: (() -> Unit)? = null,
        afterCommit: (() -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.replaceAllData(
                items = items,
                chunks = chunks,
                suggestions = suggestions,
                savedChats = savedChats,
                beforeCommit = beforeCommit,
                onCommitRollback = onCommitRollback,
            )
            afterCommit?.invoke()
            database.pruneExpiredSuggestions()
            ThumbnailLoader.clearAll()
            _items.value = database.getAllItems()
            _suggestions.value = database.getActiveSuggestions()
            _hiddenSuggestions.value = database.getHiddenSuggestions()
            _savedChats.value = database.getAllSavedChats()
        }
    }

    suspend fun loadAllChunks(expectedModelSignature: String? = null): List<StoredChunkSummary> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                database.loadAllChunks(expectedModelSignature)
            }
        }

    suspend fun searchFts(queryText: String, limit: Int = 50): Map<String, Double> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                database.searchFts(queryText, limit)
            }
        }

    suspend fun purgeAllAiIndex() = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.purgeAllAiIndex()
            _items.value = database.getAllItems()
            _suggestions.value = emptyList()
            _hiddenSuggestions.value = emptyList()
        }
    }

    suspend fun addSuggestions(suggestions: List<TimelineSuggestion>) = withContext(Dispatchers.IO) {
        if (suggestions.isEmpty()) return@withContext
        mutex.withLock {
            database.addActiveSuggestions(suggestions)
            _suggestions.value = database.getActiveSuggestions()
            _hiddenSuggestions.value = database.getHiddenSuggestions()
        }
    }

    suspend fun dismissSuggestion(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.dismissSuggestion(id)
            _suggestions.value = database.getActiveSuggestions()
            _hiddenSuggestions.value = database.getHiddenSuggestions()
        }
    }

    suspend fun restoreSuggestion(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.restoreSuggestion(id)
            _suggestions.value = database.getActiveSuggestions()
            _hiddenSuggestions.value = database.getHiddenSuggestions()
        }
    }

    suspend fun deleteSuggestion(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.deleteSuggestion(id)
            _suggestions.value = database.getActiveSuggestions()
            _hiddenSuggestions.value = database.getHiddenSuggestions()
        }
    }

    suspend fun clearHiddenSuggestions() = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.clearHiddenSuggestions()
            _hiddenSuggestions.value = emptyList()
        }
    }

    suspend fun saveChat(chat: SavedChat) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.upsertSavedChat(chat)
            val updated = _savedChats.value.filterNot { it.id == chat.id }.toMutableList()
            updated.add(0, chat)
            updated.sortByDescending { it.updatedAtEpochMs }
            _savedChats.value = updated
        }
    }

    suspend fun deleteSavedChat(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.deleteSavedChat(id)
            _savedChats.value = _savedChats.value.filterNot { it.id == id }
        }
    }

    private fun insertItemInMemoryLocked(item: TimelineItem) {
        val current = _items.value
        val updated = ArrayList<TimelineItem>(current.size + 1)
        var inserted = false
        for (existing in current) {
            if (existing.id == item.id) continue
            if (!inserted && item.createdAtEpochMs >= existing.createdAtEpochMs) {
                updated.add(item)
                inserted = true
            }
            updated.add(existing)
        }
        if (!inserted) updated.add(item)
        _items.value = updated
    }

    private inline fun updateItemInMemoryLocked(
        id: String,
        transform: (TimelineItem) -> TimelineItem,
    ) {
        val current = _items.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return
        val copy = ArrayList<TimelineItem>(current)
        copy[idx] = transform(current[idx])
        _items.value = copy
    }

    companion object {
        private const val MEDIASTORE_BATCH_SIZE = 400
        private const val MAX_THUMB_EDGE_PX = 720
        private val TITLE_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm")
    }
}

data class ExportSnapshot(
    val items: List<TimelineItem>,
    val chunks: List<TimelineChunk>,
    val suggestions: List<TimelineSuggestion>,
    val savedChats: List<SavedChat>,
)
