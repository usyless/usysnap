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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class VoiceNoteRepository(
    private val context: Context,
    private val voiceNoteProcessor: VoiceNoteProcessor = NoOpCapturePostProcessor,
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val mutex = Mutex()
    private val _notes = MutableStateFlow<List<VoiceNote>>(emptyList())
    val notes: StateFlow<List<VoiceNote>> = _notes.asStateFlow()

    val recordingsDir: File
        get() = File(context.filesDir, "recordings").apply { mkdirs() }

    private val indexFile: File
        get() = File(recordingsDir, "index.json")

    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val loaded = if (indexFile.exists()) {
                runCatching {
                    json.decodeFromString<List<VoiceNote>>(indexFile.readText())
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            // Drop any index entries whose WAV file no longer exists
            val valid = loaded
                .filter { File(recordingsDir, it.fileName).exists() }
                .sortedByDescending { it.createdAtEpochMs }
            _notes.value = valid
            if (valid.size != loaded.size) {
                persistLocked(valid)
            }
        }
    }

    fun createTargetFile(fileName: String): File = File(recordingsDir, fileName)

    fun audioFileFor(note: VoiceNote): File = File(recordingsDir, note.fileName)

    fun shareUriFor(note: VoiceNote): Uri {
        val file = audioFileFor(note)
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    suspend fun addNote(note: VoiceNote) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val updated = listOf(note) + _notes.value.filterNot { it.id == note.id }
                _notes.value = updated
                persistLocked(updated)
            }
        }
        val audioFile = audioFileFor(note)
        if (audioFile.exists()) {
            voiceNoteProcessor.onVoiceNoteSaved(note, audioFile)
        }
    }

    suspend fun renameNote(id: String, newTitle: String) = withContext(Dispatchers.IO) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return@withContext
        mutex.withLock {
            val updated = _notes.value.map {
                if (it.id == id) it.copy(title = trimmed) else it
            }
            _notes.value = updated
            persistLocked(updated)
        }
    }

    suspend fun updateTranscript(
        id: String,
        transcript: String?,
        status: ProcessingStatus,
        summary: String? = null,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val updated = _notes.value.map {
                if (it.id == id) {
                    it.copy(
                        transcript = transcript,
                        summary = summary ?: it.summary,
                        processingStatus = status,
                    )
                } else {
                    it
                }
            }
            _notes.value = updated
            persistLocked(updated)
        }
    }

    suspend fun deleteNote(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = _notes.value.find { it.id == id }
            if (target != null) {
                File(recordingsDir, target.fileName).delete()
            }
            val updated = _notes.value.filterNot { it.id == id }
            _notes.value = updated
            persistLocked(updated)
        }
    }

    private fun persistLocked(list: List<VoiceNote>) {
        val tmp = File(recordingsDir, "index.json.tmp")
        tmp.writeText(json.encodeToString(list))
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(tmp.readText())
            tmp.delete()
        }
    }
}
