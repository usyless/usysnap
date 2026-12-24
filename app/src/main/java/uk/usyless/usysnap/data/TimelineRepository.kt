package uk.usyless.usysnap.data

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

    private val _suggestions = MutableStateFlow<List<TimelineSuggestion>>(emptyList())
    val suggestions: StateFlow<List<TimelineSuggestion>> = _suggestions.asStateFlow()

    val recordingsDir: File
        get() = File(context.filesDir, "recordings").apply { mkdirs() }

    val thumbsDir: File
        get() = File(context.filesDir, "thumbs").apply { mkdirs() }

    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val loaded = database.getAllItems()
            // Clean up voice notes whose audio file was externally removed
            val valid = mutableListOf<TimelineItem>()
            for (item in loaded) {
                if (item.isVoiceNote) {
                    val fileName = item.audioFileName
                    if (fileName == null || !File(recordingsDir, fileName).exists()) {
                        database.deleteItem(item.id)
                        continue
                    }
                }
                valid.add(item)
            }
            _items.value = valid
            _suggestions.value = database.getActiveSuggestions()
        }
    }

    fun createRecordingFile(fileName: String): File = File(recordingsDir, fileName)

    fun audioFileFor(item: TimelineItem): File? {
        val name = item.audioFileName ?: return null
        return File(recordingsDir, name)
    }

    fun thumbFileFor(item: TimelineItem): File? {
        val name = item.thumbFileName ?: return null
        val file = File(thumbsDir, name)
        return if (file.exists()) file else null
    }

    fun shareUriFor(item: TimelineItem): Uri? {
        return when (item.type) {
            TimelineItemType.VOICE_NOTE -> {
                val file = audioFileFor(item)?.takeIf { it.exists() } ?: return null
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }

            TimelineItemType.SCREENSHOT -> {
                item.mediaUri?.let { Uri.parse(it) }
                    ?: thumbFileFor(item)?.let {
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
                    }
            }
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
            _items.value = database.getAllItems()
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
                val outFile = File(thumbsDir, fileName)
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
            _items.value = database.getAllItems()
            item
        }
    }

    suspend fun renameItem(id: String, newTitle: String) = withContext(Dispatchers.IO) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return@withContext
        mutex.withLock {
            database.renameItem(id, trimmed)
            _items.value = database.getAllItems()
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
                target.thumbFileName?.let { File(thumbsDir, it).delete() }
                database.deleteItem(id)
                _items.value = database.getAllItems()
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
            _items.value = database.getAllItems()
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
            _items.value = database.getAllItems()
        }
    }

    suspend fun saveChunksAndMarkIndexed(
        itemId: String,
        chunks: List<TimelineChunk>,
        embedModelSignature: String,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.replaceChunksForItem(itemId, chunks, embedModelSignature)
            _items.value = database.getAllItems()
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
        }
    }

    suspend fun purgeEmbeddingsOnly() = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.purgeEmbeddingsOnly()
            _items.value = database.getAllItems()
        }
    }

    suspend fun replaceSuggestions(suggestions: List<TimelineSuggestion>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.replaceSuggestions(suggestions)
            _suggestions.value = database.getActiveSuggestions()
        }
    }

    suspend fun dismissSuggestion(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.dismissSuggestion(id)
            _suggestions.value = database.getActiveSuggestions()
        }
    }

    companion object {
        private val TITLE_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm")
    }
}
