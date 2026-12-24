package uk.usyless.usysnap.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Scalable SQLite + FTS5 local database for UsySnap's Mind-Timeline.
 *
 * Uses WAL mode and raw binary Float32 BLOBs for vector chunks so thousands of entries
 * and embeddings load and scan in milliseconds without annotation-processor bloat.
 */
class TimelineDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA busy_timeout = 5000", null).close()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE timeline_items (
                id TEXT PRIMARY KEY NOT NULL,
                type TEXT NOT NULL,
                title TEXT NOT NULL,
                is_default_title INTEGER NOT NULL DEFAULT 1,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                audio_file_name TEXT,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                file_size_bytes INTEGER NOT NULL DEFAULT 0,
                audio_meta_json TEXT,
                media_uri TEXT,
                thumb_file_name TEXT,
                image_width INTEGER NOT NULL DEFAULT 0,
                image_height INTEGER NOT NULL DEFAULT 0,
                content_text TEXT,
                summary TEXT,
                tags_json TEXT NOT NULL DEFAULT '[]',
                signals_json TEXT NOT NULL DEFAULT '{}',
                processing_status TEXT NOT NULL DEFAULT 'NONE',
                processing_error TEXT,
                llm_model_sig TEXT,
                embed_model_sig TEXT
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_timeline_created ON timeline_items(created_at_ms DESC)")
        db.execSQL("CREATE INDEX idx_timeline_status ON timeline_items(processing_status)")
        db.execSQL("CREATE INDEX idx_timeline_media_uri ON timeline_items(media_uri)")

        db.execSQL(
            """
            CREATE TABLE timeline_chunks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                item_id TEXT NOT NULL,
                chunk_index INTEGER NOT NULL,
                chunk_text TEXT NOT NULL,
                embedding_blob BLOB NOT NULL,
                embedding_dim INTEGER NOT NULL,
                model_sig TEXT NOT NULL,
                FOREIGN KEY(item_id) REFERENCES timeline_items(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_chunks_item ON timeline_chunks(item_id)")
        db.execSQL("CREATE INDEX idx_chunks_model ON timeline_chunks(model_sig)")

        db.execSQL(
            """
            CREATE VIRTUAL TABLE timeline_fts USING fts4(
                item_id,
                title,
                content_text,
                summary,
                tags_text,
                notindexed=item_id,
                tokenize=unicode61
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE timeline_suggestions (
                id TEXT PRIMARY KEY NOT NULL,
                category TEXT NOT NULL,
                title TEXT NOT NULL,
                detail TEXT NOT NULL,
                time_hint TEXT,
                location_hint TEXT,
                source_item_ids_json TEXT NOT NULL DEFAULT '[]',
                created_at_ms INTEGER NOT NULL,
                dismissed INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_suggestions_created ON timeline_suggestions(created_at_ms DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Pre-release: clean recreate on schema bump
        db.execSQL("DROP TABLE IF EXISTS timeline_suggestions")
        db.execSQL("DROP TABLE IF EXISTS timeline_fts")
        db.execSQL("DROP TABLE IF EXISTS timeline_chunks")
        db.execSQL("DROP TABLE IF EXISTS timeline_items")
        onCreate(db)
    }

    fun getAllItems(): List<TimelineItem> {
        val db = readableDatabase
        val result = ArrayList<TimelineItem>()
        db.query(
            "timeline_items",
            null,
            null,
            null,
            null,
            null,
            "created_at_ms DESC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(cursor.toTimelineItem())
            }
        }
        return result
    }

    fun getItemById(id: String): TimelineItem? {
        val db = readableDatabase
        db.query(
            "timeline_items",
            null,
            "id = ?",
            arrayOf(id),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toTimelineItem() else null
        }
    }

    fun hasMediaUri(mediaUri: String): Boolean {
        val db = readableDatabase
        db.rawQuery(
            "SELECT 1 FROM timeline_items WHERE media_uri = ? LIMIT 1",
            arrayOf(mediaUri),
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    fun upsertItem(item: TimelineItem) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict(
                "timeline_items",
                null,
                item.toContentValues(),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            syncFtsLocked(db, item)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun renameItem(id: String, newTitle: String) {
        val db = writableDatabase
        val existing = getItemById(id) ?: return
        val updated = existing.copy(
            title = newTitle,
            isDefaultTitle = false,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("title", updated.title)
                put("is_default_title", 0)
                put("updated_at_ms", updated.updatedAtEpochMs)
            }
            db.update("timeline_items", cv, "id = ?", arrayOf(id))
            syncFtsLocked(db, updated)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateProcessingStatus(id: String, status: ProcessingStatus, error: String? = null) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("processing_status", status.name)
            put("processing_error", error)
            put("updated_at_ms", System.currentTimeMillis())
        }
        db.update("timeline_items", cv, "id = ?", arrayOf(id))
    }

    fun saveLlmExtraction(
        id: String,
        newTitle: String?,
        contentText: String,
        summary: String?,
        tags: List<String>,
        signals: ExtractedSignals,
        llmModelSignature: String,
        status: ProcessingStatus,
    ) {
        val db = writableDatabase
        val existing = getItemById(id) ?: return
        val resolvedTitle = if (existing.isDefaultTitle && !newTitle.isNullOrBlank()) {
            newTitle.trim()
        } else {
            existing.title
        }
        val updated = existing.copy(
            title = resolvedTitle,
            contentText = contentText,
            summary = summary,
            tags = tags,
            signals = signals,
            llmModelSignature = llmModelSignature,
            processingStatus = status,
            processingError = null,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("title", updated.title)
                put("content_text", updated.contentText)
                put("summary", updated.summary)
                put("tags_json", json.encodeToString(updated.tags))
                put("signals_json", json.encodeToString(updated.signals))
                put("llm_model_sig", updated.llmModelSignature)
                put("processing_status", updated.processingStatus.name)
                putNull("processing_error")
                put("updated_at_ms", updated.updatedAtEpochMs)
            }
            db.update("timeline_items", cv, "id = ?", arrayOf(id))
            syncFtsLocked(db, updated)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun replaceChunksForItem(
        itemId: String,
        chunks: List<TimelineChunk>,
        embedModelSignature: String,
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("timeline_chunks", "item_id = ?", arrayOf(itemId))
            for (chunk in chunks) {
                val cv = ContentValues().apply {
                    put("item_id", itemId)
                    put("chunk_index", chunk.chunkIndex)
                    put("chunk_text", chunk.chunkText)
                    put("embedding_blob", encodeFloatArray(chunk.embedding))
                    put("embedding_dim", chunk.embedding.size)
                    put("model_sig", embedModelSignature)
                }
                db.insert("timeline_chunks", null, cv)
            }
            val itemCv = ContentValues().apply {
                put("embed_model_sig", embedModelSignature)
                put("processing_status", ProcessingStatus.COMPLETED.name)
                putNull("processing_error")
                put("updated_at_ms", System.currentTimeMillis())
            }
            db.update("timeline_items", itemCv, "id = ?", arrayOf(itemId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadAllChunks(expectedModelSignature: String? = null): List<StoredChunkSummary> {
        val db = readableDatabase
        val result = ArrayList<StoredChunkSummary>()
        val selection = if (expectedModelSignature != null) "model_sig = ?" else null
        val args = if (expectedModelSignature != null) arrayOf(expectedModelSignature) else null
        db.query(
            "timeline_chunks",
            arrayOf("item_id", "chunk_index", "chunk_text", "embedding_blob"),
            selection,
            args,
            null,
            null,
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val itemId = cursor.getString(0)
                val chunkIndex = cursor.getInt(1)
                val text = cursor.getString(2)
                val blob = cursor.getBlob(3)
                val vector = decodeFloatArray(blob)
                if (vector.isNotEmpty()) {
                    result.add(StoredChunkSummary(itemId, chunkIndex, text, vector))
                }
            }
        }
        return result
    }

    fun searchFts(queryText: String, limit: Int = 50): Map<String, Double> {
        val tokens = queryText
            .lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
            .distinct()
            .take(8)
        if (tokens.isEmpty()) return emptyMap()

        // Prefix match each token with OR so natural language questions still match keywords
        val matchExpr = tokens.joinToString(" OR ") { "$it*" }
        val db = readableDatabase
        val scores = LinkedHashMap<String, Double>()
        try {
            db.rawQuery(
                "SELECT item_id, title, content_text, summary, tags_text FROM timeline_fts WHERE timeline_fts MATCH ? LIMIT ?",
                arrayOf(matchExpr, limit.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val itemId = cursor.getString(0)
                    val titleLower = cursor.getString(1).orEmpty().lowercase()
                    val contentLower = cursor.getString(2).orEmpty().lowercase()
                    val summaryLower = cursor.getString(3).orEmpty().lowercase()
                    val tagsLower = cursor.getString(4).orEmpty().lowercase()

                    var score = 0.0
                    for (tok in tokens) {
                        if (titleLower.contains(tok)) score += 3.0
                        if (tagsLower.contains(tok)) score += 2.5
                        if (summaryLower.contains(tok)) score += 2.0
                        if (contentLower.contains(tok)) score += 1.0
                    }
                    scores[itemId] = score.coerceAtLeast(0.5)
                }
            }
        } catch (_: Exception) {}
        return scores
    }

    fun deleteItem(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("timeline_chunks", "item_id = ?", arrayOf(id))
            db.delete("timeline_fts", "item_id = ?", arrayOf(id))
            db.delete("timeline_items", "id = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Purges all AI-derived content (transcripts/OCR, summaries, tags, signals, vector chunks,
     * and suggestions) so the entire timeline is cleanly re-indexed under a new model.
     */
    fun purgeAllAiIndex() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("timeline_chunks", null, null)
            db.delete("timeline_suggestions", null, null)
            db.delete("timeline_fts", null, null)

            val cv = ContentValues().apply {
                putNull("content_text")
                putNull("summary")
                put("tags_json", "[]")
                put("signals_json", "{}")
                put("processing_status", ProcessingStatus.NONE.name)
                putNull("processing_error")
                putNull("llm_model_sig")
                putNull("embed_model_sig")
                put("updated_at_ms", System.currentTimeMillis())
            }
            db.update("timeline_items", cv, null, null)

            // Re-seed FTS with item titles so title search keeps working immediately
            db.rawQuery("SELECT id, title FROM timeline_items", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val ftsCv = ContentValues().apply {
                        put("item_id", cursor.getString(0))
                        put("title", cursor.getString(1))
                        put("content_text", "")
                        put("summary", "")
                        put("tags_text", "")
                    }
                    db.insert("timeline_fts", null, ftsCv)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Purges only vector embeddings when only the embedding model changes, preserving
     * expensive Gemma 4 transcriptions & screenshot analyses.
     */
    fun purgeEmbeddingsOnly() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("timeline_chunks", null, null)
            val cv = ContentValues().apply {
                putNull("embed_model_sig")
                put("processing_status", ProcessingStatus.QUEUED.name)
                putNull("processing_error")
                put("updated_at_ms", System.currentTimeMillis())
            }
            db.update(
                "timeline_items",
                cv,
                "content_text IS NOT NULL AND content_text != ''",
                null,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getActiveSuggestions(): List<TimelineSuggestion> {
        val db = readableDatabase
        val result = ArrayList<TimelineSuggestion>()
        db.query(
            "timeline_suggestions",
            null,
            "dismissed = 0",
            null,
            null,
            null,
            "created_at_ms DESC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val catName = cursor.getString(cursor.getColumnIndexOrThrow("category"))
                val category = runCatching { SuggestionCategory.valueOf(catName) }
                    .getOrDefault(SuggestionCategory.NOTE)
                val sourcesJson = cursor.getString(cursor.getColumnIndexOrThrow("source_item_ids_json"))
                val sources = runCatching { json.decodeFromString<List<String>>(sourcesJson) }
                    .getOrDefault(emptyList())
                result.add(
                    TimelineSuggestion(
                        id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
                        category = category,
                        title = cursor.getString(cursor.getColumnIndexOrThrow("title")),
                        detail = cursor.getString(cursor.getColumnIndexOrThrow("detail")),
                        timeHint = cursor.getString(cursor.getColumnIndexOrThrow("time_hint")),
                        locationHint = cursor.getString(cursor.getColumnIndexOrThrow("location_hint")),
                        sourceItemIds = sources,
                        createdAtEpochMs = cursor.getLong(cursor.getColumnIndexOrThrow("created_at_ms")),
                        dismissed = cursor.getInt(cursor.getColumnIndexOrThrow("dismissed")) != 0,
                    ),
                )
            }
        }
        return result
    }

    fun replaceSuggestions(suggestions: List<TimelineSuggestion>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("timeline_suggestions", null, null)
            for (s in suggestions) {
                val cv = ContentValues().apply {
                    put("id", s.id)
                    put("category", s.category.name)
                    put("title", s.title)
                    put("detail", s.detail)
                    put("time_hint", s.timeHint)
                    put("location_hint", s.locationHint)
                    put("source_item_ids_json", json.encodeToString(s.sourceItemIds))
                    put("created_at_ms", s.createdAtEpochMs)
                    put("dismissed", if (s.dismissed) 1 else 0)
                }
                db.insertWithOnConflict(
                    "timeline_suggestions",
                    null,
                    cv,
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun dismissSuggestion(id: String) {
        val db = writableDatabase
        val cv = ContentValues().apply { put("dismissed", 1) }
        db.update("timeline_suggestions", cv, "id = ?", arrayOf(id))
    }

    private fun syncFtsLocked(db: SQLiteDatabase, item: TimelineItem) {
        db.delete("timeline_fts", "item_id = ?", arrayOf(item.id))
        val cv = ContentValues().apply {
            put("item_id", item.id)
            put("title", item.title)
            put("content_text", item.contentText.orEmpty())
            put("summary", item.summary.orEmpty())
            put("tags_text", item.tags.joinToString(" "))
        }
        db.insert("timeline_fts", null, cv)
    }

    private fun TimelineItem.toContentValues(): ContentValues = ContentValues().apply {
        put("id", id)
        put("type", type.name)
        put("title", title)
        put("is_default_title", if (isDefaultTitle) 1 else 0)
        put("created_at_ms", createdAtEpochMs)
        put("updated_at_ms", updatedAtEpochMs)
        put("audio_file_name", audioFileName)
        put("duration_ms", durationMs)
        put("file_size_bytes", fileSizeBytes)
        put("audio_meta_json", audioMeta?.let { json.encodeToString(it) })
        put("media_uri", mediaUri)
        put("thumb_file_name", thumbFileName)
        put("image_width", imageWidth)
        put("image_height", imageHeight)
        put("content_text", contentText)
        put("summary", summary)
        put("tags_json", json.encodeToString(tags))
        put("signals_json", json.encodeToString(signals))
        put("processing_status", processingStatus.name)
        put("processing_error", processingError)
        put("llm_model_sig", llmModelSignature)
        put("embed_model_sig", embedModelSignature)
    }

    private fun Cursor.toTimelineItem(): TimelineItem {
        val type = runCatching {
            TimelineItemType.valueOf(getString(getColumnIndexOrThrow("type")))
        }.getOrDefault(TimelineItemType.VOICE_NOTE)

        val audioMetaJson = getString(getColumnIndexOrThrow("audio_meta_json"))
        val audioMeta = audioMetaJson?.let {
            runCatching { json.decodeFromString<AudioMetadata>(it) }.getOrNull()
        }
        val tagsJson = getString(getColumnIndexOrThrow("tags_json")).orEmpty()
        val tags = runCatching { json.decodeFromString<List<String>>(tagsJson) }.getOrDefault(emptyList())
        val signalsJson = getString(getColumnIndexOrThrow("signals_json")).orEmpty()
        val signals = runCatching { json.decodeFromString<ExtractedSignals>(signalsJson) }
            .getOrDefault(ExtractedSignals())
        val status = runCatching {
            ProcessingStatus.valueOf(getString(getColumnIndexOrThrow("processing_status")))
        }.getOrDefault(ProcessingStatus.NONE)

        return TimelineItem(
            id = getString(getColumnIndexOrThrow("id")),
            type = type,
            title = getString(getColumnIndexOrThrow("title")),
            isDefaultTitle = getInt(getColumnIndexOrThrow("is_default_title")) != 0,
            createdAtEpochMs = getLong(getColumnIndexOrThrow("created_at_ms")),
            updatedAtEpochMs = getLong(getColumnIndexOrThrow("updated_at_ms")),
            audioFileName = getString(getColumnIndexOrThrow("audio_file_name")),
            durationMs = getLong(getColumnIndexOrThrow("duration_ms")),
            fileSizeBytes = getLong(getColumnIndexOrThrow("file_size_bytes")),
            audioMeta = audioMeta,
            mediaUri = getString(getColumnIndexOrThrow("media_uri")),
            thumbFileName = getString(getColumnIndexOrThrow("thumb_file_name")),
            imageWidth = getInt(getColumnIndexOrThrow("image_width")),
            imageHeight = getInt(getColumnIndexOrThrow("image_height")),
            contentText = getString(getColumnIndexOrThrow("content_text")),
            summary = getString(getColumnIndexOrThrow("summary")),
            tags = tags,
            signals = signals,
            processingStatus = status,
            processingError = getString(getColumnIndexOrThrow("processing_error")),
            llmModelSignature = getString(getColumnIndexOrThrow("llm_model_sig")),
            embedModelSignature = getString(getColumnIndexOrThrow("embed_model_sig")),
        )
    }

    companion object {
        private const val DB_NAME = "usysnap_timeline.db"
        private const val DB_VERSION = 1

        fun encodeFloatArray(values: FloatArray): ByteArray {
            val buf = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in values) {
                buf.putFloat(v)
            }
            return buf.array()
        }

        fun decodeFloatArray(bytes: ByteArray): FloatArray {
            if (bytes.size < 4 || bytes.size % 4 != 0) return FloatArray(0)
            val count = bytes.size / 4
            val out = FloatArray(count)
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                out[i] = buf.float
            }
            return out
        }
    }
}
