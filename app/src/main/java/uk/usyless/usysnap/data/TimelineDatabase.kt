package uk.usyless.usysnap.data

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Standalone bundled SQLite + native FTS5 database for UsySnap's Mind-Timeline.
 *
 * Uses `androidx.sqlite:sqlite-bundled` (`BundledSQLiteDriver`) directly—zero Room/KSP codegen
 * overhead—with WAL mode, `busy_timeout = 5000` for safe multi-process access with `:ai`,
 * FTS5 (`porter unicode61` + `bm25()` weighted ranking), and binary Float32 BLOB vector chunks.
 */
class TimelineDatabase private constructor(
    private val dbPath: String,
) : AutoCloseable {

    constructor(context: Context) : this(
        context.getDatabasePath(DB_NAME).apply { parentFile?.mkdirs() }.absolutePath,
    )

    private val driver = BundledSQLiteDriver()
    private val dbLock = Any()
    private var connection: SQLiteConnection? = null

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun ensureConnectionLocked(): SQLiteConnection {
        connection?.let { return it }
        val conn = driver.open(dbPath)
        try {
            conn.execSQL("PRAGMA busy_timeout = 5000")
            conn.execSQL("PRAGMA journal_mode = WAL")
            conn.execSQL("PRAGMA synchronous = NORMAL")
            conn.execSQL("PRAGMA foreign_keys = ON")

            val currentVersion = readUserVersionLocked(conn)
            when {
                currentVersion > DB_VERSION -> {
                    error("Cannot downgrade TimelineDatabase from v$currentVersion to v$DB_VERSION")
                }

                currentVersion < DB_VERSION || !isV4SchemaCompleteLocked(conn) -> {
                    // Re-check version & schema columns inside BEGIN IMMEDIATE so concurrent
                    // main-process and :ai startups never race DROP TABLE or ALTER TABLE.
                    inWriteTransactionLocked(conn) {
                        val txVersion = readUserVersionLocked(conn)
                        when {
                            txVersion < BUNDLED_FTS5_MIN_VERSION -> {
                                recreateSchemaInTxLocked(conn)
                            }

                            txVersion < DB_VERSION -> {
                                migrateSchemaInTxLocked(conn, fromVersion = txVersion)
                            }

                            txVersion > DB_VERSION -> {
                                error("Cannot downgrade TimelineDatabase from v$txVersion to v$DB_VERSION")
                            }

                            else -> {
                                ensureSavedChatsTableLocked(conn)
                                ensureSuggestionsSchemaLocked(conn)
                                ensureAsrModelSigColumnLocked(conn)
                            }
                        }
                    }
                }
            }
            connection = conn
            return conn
        } catch (t: Throwable) {
            try {
                conn.close()
            } catch (_: Throwable) {}
            throw t
        }
    }

    private fun readUserVersionLocked(conn: SQLiteConnection): Int =
        conn.prepare("PRAGMA user_version").use { stmt ->
            if (stmt.step()) stmt.getLong(0).toInt() else 0
        }

    private fun isV4SchemaCompleteLocked(conn: SQLiteConnection): Boolean {
        var hasStandaloneCol = false
        conn.prepare("PRAGMA table_info(saved_chats)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "is_standalone") {
                    hasStandaloneCol = true
                    break
                }
            }
        }
        if (!hasStandaloneCol) return false

        var hasDismissedAtCol = false
        conn.prepare("PRAGMA table_info(timeline_suggestions)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "dismissed_at_ms") {
                    hasDismissedAtCol = true
                    break
                }
            }
        }
        if (!hasDismissedAtCol) return false

        var hasAsrModelSigCol = false
        conn.prepare("PRAGMA table_info(timeline_items)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "asr_model_sig") {
                    hasAsrModelSigCol = true
                    break
                }
            }
        }
        return hasAsrModelSigCol
    }

    private fun recreateSchemaInTxLocked(conn: SQLiteConnection) {
        // Pre-release clean recreate (upgrades from legacy platform SQLite FTS4 -> bundled FTS5)
        conn.execSQL("DROP TABLE IF EXISTS saved_chats")
            conn.execSQL("DROP TABLE IF EXISTS timeline_suggestions")
            conn.execSQL("DROP TABLE IF EXISTS timeline_fts")
            conn.execSQL("DROP TABLE IF EXISTS timeline_chunks")
            conn.execSQL("DROP TABLE IF EXISTS timeline_items")

            conn.execSQL(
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
                    local_image_file_name TEXT,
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
                    embed_model_sig TEXT,
                    asr_model_sig TEXT
                )
                """.trimIndent(),
            )
            conn.execSQL("CREATE INDEX idx_timeline_created ON timeline_items(created_at_ms DESC)")
            conn.execSQL("CREATE INDEX idx_timeline_status ON timeline_items(processing_status)")
            conn.execSQL("CREATE INDEX idx_timeline_media_uri ON timeline_items(media_uri)")

            conn.execSQL(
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
            conn.execSQL("CREATE INDEX idx_chunks_item ON timeline_chunks(item_id)")
            conn.execSQL("CREATE INDEX idx_chunks_model ON timeline_chunks(model_sig)")

            conn.execSQL(
                """
                CREATE VIRTUAL TABLE timeline_fts USING fts5(
                    item_id UNINDEXED,
                    title,
                    content_text,
                    summary,
                    tags_text,
                    tokenize='porter unicode61 remove_diacritics 2',
                    prefix='2 3'
                )
                """.trimIndent(),
            )

            conn.execSQL(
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
                    dismissed INTEGER NOT NULL DEFAULT 0,
                    dismissed_at_ms INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
        conn.execSQL("CREATE INDEX idx_suggestions_created ON timeline_suggestions(created_at_ms DESC)")
        conn.execSQL("CREATE INDEX idx_suggestions_dismissed ON timeline_suggestions(dismissed, dismissed_at_ms DESC, created_at_ms DESC)")
        ensureSavedChatsTableLocked(conn)
        conn.execSQL("PRAGMA user_version = $DB_VERSION")
    }

    /**
     * Incremental, non-destructive schema migrations for bundled FTS5 databases (v3+).
     *
     * Whenever [DB_VERSION] is incremented above [BUNDLED_FTS5_MIN_VERSION], add a corresponding
     * `if (version == N)` migration block here (using `ALTER TABLE` / `CREATE TABLE IF NOT EXISTS`)
     * rather than dropping tables. An unhandled version bump fails loudly instead of wiping user data.
     */
    private fun migrateSchemaInTxLocked(conn: SQLiteConnection, fromVersion: Int) {
        ensureSavedChatsTableLocked(conn)
        ensureSuggestionsSchemaLocked(conn)

        var version = fromVersion
        if (version == 3) {
            ensureAsrModelSigColumnLocked(conn)
            version = 4
        }

        check(version == DB_VERSION) {
            "Missing incremental migration path in TimelineDatabase from v$version to v$DB_VERSION. " +
                "Add non-destructive ALTER TABLE migrations in migrateSchemaInTxLocked()."
        }
        conn.execSQL("PRAGMA user_version = $DB_VERSION")
    }

    private fun ensureAsrModelSigColumnLocked(conn: SQLiteConnection) {
        var hasAsrModelSigCol = false
        conn.prepare("PRAGMA table_info(timeline_items)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "asr_model_sig") {
                    hasAsrModelSigCol = true
                    break
                }
            }
        }
        if (!hasAsrModelSigCol) {
            conn.execSQL("ALTER TABLE timeline_items ADD COLUMN asr_model_sig TEXT")
        }
    }

    private fun ensureSavedChatsTableLocked(conn: SQLiteConnection) {
        conn.execSQL(
            """
            CREATE TABLE IF NOT EXISTS saved_chats (
                id TEXT PRIMARY KEY NOT NULL,
                title TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                turns_json TEXT NOT NULL DEFAULT '[]',
                is_standalone INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        var hasStandaloneCol = false
        conn.prepare("PRAGMA table_info(saved_chats)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "is_standalone") {
                    hasStandaloneCol = true
                    break
                }
            }
        }
        if (!hasStandaloneCol) {
            conn.execSQL("ALTER TABLE saved_chats ADD COLUMN is_standalone INTEGER NOT NULL DEFAULT 0")
        }
        conn.execSQL("CREATE INDEX IF NOT EXISTS idx_saved_chats_updated ON saved_chats(updated_at_ms DESC)")
    }

    private fun ensureSuggestionsSchemaLocked(conn: SQLiteConnection) {
        var hasDismissedAtCol = false
        conn.prepare("PRAGMA table_info(timeline_suggestions)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(1) == "dismissed_at_ms") {
                    hasDismissedAtCol = true
                    break
                }
            }
        }
        if (!hasDismissedAtCol) {
            conn.execSQL("ALTER TABLE timeline_suggestions ADD COLUMN dismissed_at_ms INTEGER NOT NULL DEFAULT 0")
        }
        conn.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_suggestions_dismissed ON timeline_suggestions(dismissed, dismissed_at_ms DESC, created_at_ms DESC)",
        )
    }

    private inline fun <T> withDb(block: (SQLiteConnection) -> T): T = synchronized(dbLock) {
        block(ensureConnectionLocked())
    }

    private inline fun <T> inWriteTransactionLocked(
        conn: SQLiteConnection,
        block: () -> T,
    ): T {
        conn.execSQL("BEGIN IMMEDIATE")
        try {
            val result = block()
            conn.execSQL("COMMIT")
            return result
        } catch (t: Throwable) {
            try {
                conn.execSQL("ROLLBACK")
            } catch (_: Throwable) {}
            throw t
        }
    }

    override fun close() = synchronized(dbLock) {
        try {
            connection?.close()
        } catch (_: Throwable) {}
        connection = null
    }

    fun getAllItems(): List<TimelineItem> = withDb { conn ->
        val result = ArrayList<TimelineItem>()
        conn.prepare("$SELECT_ALL_ITEMS_SQL ORDER BY created_at_ms DESC").use { stmt ->
            while (stmt.step()) {
                result.add(stmt.toTimelineItem())
            }
        }
        result
    }

    fun getItemById(id: String): TimelineItem? = withDb { conn ->
        getItemByIdLocked(conn, id)
    }

    private fun getItemByIdLocked(conn: SQLiteConnection, id: String): TimelineItem? {
        return conn.prepare("$SELECT_ALL_ITEMS_SQL WHERE id = ? LIMIT 1").use { stmt ->
            stmt.bindText(1, id)
            if (stmt.step()) stmt.toTimelineItem() else null
        }
    }

    fun hasMediaUri(mediaUri: String): Boolean = withDb { conn ->
        conn.prepare("SELECT 1 FROM timeline_items WHERE media_uri = ? LIMIT 1").use { stmt ->
            stmt.bindText(1, mediaUri)
            stmt.step()
        }
    }

    fun upsertItem(item: TimelineItem) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            upsertItemLocked(conn, item)
            syncFtsLocked(conn, item)
        }
    }

    private fun upsertItemLocked(conn: SQLiteConnection, item: TimelineItem) {
        conn.prepare(UPSERT_ITEM_SQL).use { stmt ->
            stmt.bindText(1, item.id)
            stmt.bindText(2, item.type.name)
            stmt.bindText(3, item.title)
            stmt.bindLong(4, if (item.isDefaultTitle) 1L else 0L)
            stmt.bindLong(5, item.createdAtEpochMs)
            stmt.bindLong(6, item.updatedAtEpochMs)
            stmt.bindTextOrNull(7, item.audioFileName)
            stmt.bindLong(8, item.durationMs)
            stmt.bindLong(9, item.fileSizeBytes)
            stmt.bindTextOrNull(10, item.audioMeta?.let { json.encodeToString(it) })
            stmt.bindTextOrNull(11, item.mediaUri)
            stmt.bindTextOrNull(12, item.localImageFileName)
            stmt.bindTextOrNull(13, item.thumbFileName)
            stmt.bindLong(14, item.imageWidth.toLong())
            stmt.bindLong(15, item.imageHeight.toLong())
            stmt.bindTextOrNull(16, item.contentText)
            stmt.bindTextOrNull(17, item.summary)
            stmt.bindText(18, json.encodeToString(item.tags))
            stmt.bindText(19, json.encodeToString(item.signals))
            stmt.bindText(20, item.processingStatus.name)
            stmt.bindTextOrNull(21, item.processingError)
            stmt.bindTextOrNull(22, item.llmModelSignature)
            stmt.bindTextOrNull(23, item.embedModelSignature)
            stmt.bindTextOrNull(24, item.asrModelSignature)
            stmt.step()
        }
    }

    fun renameItem(id: String, newTitle: String) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            val existing = getItemByIdLocked(conn, id) ?: return@inWriteTransactionLocked
            val updated = existing.copy(
                title = newTitle,
                isDefaultTitle = false,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
            conn.prepare(
                "UPDATE timeline_items SET title = ?, is_default_title = 0, updated_at_ms = ? WHERE id = ?",
            ).use { stmt ->
                stmt.bindText(1, updated.title)
                stmt.bindLong(2, updated.updatedAtEpochMs)
                stmt.bindText(3, id)
                stmt.step()
            }
            syncFtsLocked(conn, updated)
        }
    }

    fun updateProcessingStatus(id: String, status: ProcessingStatus, error: String? = null) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.prepare(
                "UPDATE timeline_items SET processing_status = ?, processing_error = ?, updated_at_ms = ? WHERE id = ?",
            ).use { stmt ->
                stmt.bindText(1, status.name)
                stmt.bindTextOrNull(2, error)
                stmt.bindLong(3, System.currentTimeMillis())
                stmt.bindText(4, id)
                stmt.step()
            }
        }
    }

    /**
     * Resets any rows left in `PROCESSING` after a force-stop, crash, or OOM kill so they never
     * stay stuck showing an active indexing spinner. Items that already finished Gemma 4 extraction
     * drop back to `QUEUED` (ready for embedding); items with no text yet drop back to `NONE`.
     */
    fun recoverInterruptedProcessing() = withDb { conn ->
        inWriteTransactionLocked(conn) {
            val now = System.currentTimeMillis()
            conn.prepare(
                """
                UPDATE timeline_items
                SET processing_status = CASE
                        WHEN llm_model_sig IS NOT NULL AND llm_model_sig != '' THEN ?
                        ELSE ?
                    END,
                    updated_at_ms = ?
                WHERE processing_status = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, ProcessingStatus.QUEUED.name)
                stmt.bindText(2, ProcessingStatus.NONE.name)
                stmt.bindLong(3, now)
                stmt.bindText(4, ProcessingStatus.PROCESSING.name)
                stmt.step()
            }
        }
    }

    fun saveVoiceTranscript(
        id: String,
        transcript: String,
        asrModelSignature: String,
        status: ProcessingStatus,
    ) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            val existing = getItemByIdLocked(conn, id) ?: return@inWriteTransactionLocked
            val updated = existing.copy(
                contentText = transcript,
                asrModelSignature = asrModelSignature,
                processingStatus = status,
                processingError = null,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
            conn.prepare(
                """
                UPDATE timeline_items
                SET content_text = ?,
                    asr_model_sig = ?,
                    processing_status = ?,
                    processing_error = NULL,
                    updated_at_ms = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, updated.contentText.orEmpty())
                stmt.bindText(2, asrModelSignature)
                stmt.bindText(3, updated.processingStatus.name)
                stmt.bindLong(4, updated.updatedAtEpochMs)
                stmt.bindText(5, id)
                stmt.step()
            }
            syncFtsLocked(conn, updated)
        }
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
    ) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            val existing = getItemByIdLocked(conn, id) ?: return@inWriteTransactionLocked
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
            conn.prepare(
                """
                UPDATE timeline_items
                SET title = ?,
                    content_text = ?,
                    summary = ?,
                    tags_json = ?,
                    signals_json = ?,
                    llm_model_sig = ?,
                    processing_status = ?,
                    processing_error = NULL,
                    updated_at_ms = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, updated.title)
                stmt.bindTextOrNull(2, updated.contentText)
                stmt.bindTextOrNull(3, updated.summary)
                stmt.bindText(4, json.encodeToString(updated.tags))
                stmt.bindText(5, json.encodeToString(updated.signals))
                stmt.bindTextOrNull(6, updated.llmModelSignature)
                stmt.bindText(7, updated.processingStatus.name)
                stmt.bindLong(8, updated.updatedAtEpochMs)
                stmt.bindText(9, id)
                stmt.step()
            }
            syncFtsLocked(conn, updated)
        }
    }

    fun replaceChunksForItem(
        itemId: String,
        chunks: List<TimelineChunk>,
        embedModelSignature: String,
    ) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            // Item may have been deleted concurrently from the main process while `:ai` was embedding.
            if (getItemByIdLocked(conn, itemId) == null) return@inWriteTransactionLocked

            conn.prepare("DELETE FROM timeline_chunks WHERE item_id = ?").use { stmt ->
                stmt.bindText(1, itemId)
                stmt.step()
            }
            conn.prepare(
                """
                INSERT INTO timeline_chunks (item_id, chunk_index, chunk_text, embedding_blob, embedding_dim, model_sig)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                for (chunk in chunks) {
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindText(1, itemId)
                    stmt.bindLong(2, chunk.chunkIndex.toLong())
                    stmt.bindText(3, chunk.chunkText)
                    stmt.bindBlob(4, encodeFloatArray(chunk.embedding))
                    stmt.bindLong(5, chunk.embedding.size.toLong())
                    stmt.bindText(6, embedModelSignature)
                    stmt.step()
                }
            }
            conn.prepare(
                """
                UPDATE timeline_items
                SET embed_model_sig = ?,
                    processing_status = ?,
                    processing_error = NULL,
                    updated_at_ms = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, embedModelSignature)
                stmt.bindText(2, ProcessingStatus.COMPLETED.name)
                stmt.bindLong(3, System.currentTimeMillis())
                stmt.bindText(4, itemId)
                stmt.step()
            }
        }
    }

    fun loadAllChunksFull(): List<TimelineChunk> = withDb { conn ->
        val result = ArrayList<TimelineChunk>()
        conn.prepare(
            "SELECT id, item_id, chunk_index, chunk_text, embedding_blob, model_sig FROM timeline_chunks ORDER BY item_id, chunk_index",
        ).use { stmt ->
            while (stmt.step()) {
                val vector = decodeFloatArray(stmt.getBlob(4))
                if (vector.isNotEmpty()) {
                    result.add(
                        TimelineChunk(
                            id = stmt.getLong(0),
                            itemId = stmt.getText(1),
                            chunkIndex = stmt.getLong(2).toInt(),
                            chunkText = stmt.getText(3),
                            embedding = vector,
                            modelSignature = stmt.getText(5),
                        ),
                    )
                }
            }
        }
        result
    }

    /**
     * Atomically replaces all timeline items, vector chunks, suggestions, and saved chats
     * during a global backup restore, rebuilding the FTS5 index cleanly.
     *
     * [beforeCommit] runs inside the write transaction immediately before `COMMIT` so external
     * directory swaps abort the SQLite transaction cleanly on failure; [onCommitRollback] runs
     * if `COMMIT` itself fails after [beforeCommit] succeeded.
     */
    fun replaceAllData(
        items: List<TimelineItem>,
        chunks: List<TimelineChunk>,
        suggestions: List<TimelineSuggestion>,
        savedChats: List<SavedChat>,
        beforeCommit: (() -> Unit)? = null,
        onCommitRollback: (() -> Unit)? = null,
    ) = withDb { conn ->
        conn.execSQL("BEGIN IMMEDIATE")
        var beforeCommitCompleted = false
        try {
            conn.execSQL("DELETE FROM saved_chats")
            conn.execSQL("DELETE FROM timeline_suggestions")
            conn.execSQL("DELETE FROM timeline_chunks")
            conn.execSQL("DELETE FROM timeline_fts")
            conn.execSQL("DELETE FROM timeline_items")

            for (item in items) {
                upsertItemLocked(conn, item)
                syncFtsLocked(conn, item)
            }

            val validItemIds = items.map { it.id }.toSet()
            conn.prepare(
                """
                INSERT INTO timeline_chunks (item_id, chunk_index, chunk_text, embedding_blob, embedding_dim, model_sig)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                for (chunk in chunks) {
                    if (chunk.itemId !in validItemIds || chunk.embedding.isEmpty()) continue
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindText(1, chunk.itemId)
                    stmt.bindLong(2, chunk.chunkIndex.toLong())
                    stmt.bindText(3, chunk.chunkText)
                    stmt.bindBlob(4, encodeFloatArray(chunk.embedding))
                    stmt.bindLong(5, chunk.embedding.size.toLong())
                    stmt.bindText(6, chunk.modelSignature)
                    stmt.step()
                }
            }

            conn.prepare(
                """
                INSERT OR REPLACE INTO timeline_suggestions
                    (id, category, title, detail, time_hint, location_hint, source_item_ids_json, created_at_ms, dismissed, dismissed_at_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                for (s in suggestions) {
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindText(1, s.id)
                    stmt.bindText(2, s.category.name)
                    stmt.bindText(3, s.title)
                    stmt.bindText(4, s.detail)
                    stmt.bindTextOrNull(5, s.timeHint)
                    stmt.bindTextOrNull(6, s.locationHint)
                    stmt.bindText(7, json.encodeToString(s.sourceItemIds))
                    stmt.bindLong(8, s.createdAtEpochMs)
                    stmt.bindLong(9, if (s.dismissed) 1L else 0L)
                    stmt.bindLong(10, s.dismissedAtEpochMs ?: if (s.dismissed) s.createdAtEpochMs else 0L)
                    stmt.step()
                }
            }

            conn.prepare(
                """
                INSERT OR REPLACE INTO saved_chats (id, title, created_at_ms, updated_at_ms, turns_json, is_standalone)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                for (chat in savedChats) {
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindText(1, chat.id)
                    stmt.bindText(2, chat.title)
                    stmt.bindLong(3, chat.createdAtEpochMs)
                    stmt.bindLong(4, chat.updatedAtEpochMs)
                    stmt.bindText(5, json.encodeToString(chat.turns))
                    stmt.bindLong(6, if (chat.isStandalone) 1L else 0L)
                    stmt.step()
                }
            }

            beforeCommit?.invoke()
            beforeCommitCompleted = true
            conn.execSQL("COMMIT")
        } catch (t: Throwable) {
            try {
                conn.execSQL("ROLLBACK")
            } catch (_: Throwable) {}
            if (beforeCommitCompleted) {
                try {
                    onCommitRollback?.invoke()
                } catch (_: Throwable) {}
            }
            throw t
        }
    }

    fun loadAllChunks(expectedModelSignature: String? = null): List<StoredChunkSummary> = withDb { conn ->
        val result = ArrayList<StoredChunkSummary>()
        val sql = if (expectedModelSignature != null) {
            "SELECT item_id, chunk_index, chunk_text, embedding_blob FROM timeline_chunks WHERE model_sig = ?"
        } else {
            "SELECT item_id, chunk_index, chunk_text, embedding_blob FROM timeline_chunks"
        }
        conn.prepare(sql).use { stmt ->
            if (expectedModelSignature != null) {
                stmt.bindText(1, expectedModelSignature)
            }
            while (stmt.step()) {
                val itemId = stmt.getText(0)
                val chunkIndex = stmt.getLong(1).toInt()
                val text = stmt.getText(2)
                val blob = stmt.getBlob(3)
                val vector = decodeFloatArray(blob)
                if (vector.isNotEmpty()) {
                    result.add(StoredChunkSummary(itemId, chunkIndex, text, vector))
                }
            }
        }
        result
    }

    /**
     * Native FTS5 lexical search using weighted `bm25()` ranking across title (4.0), tags (3.0),
     * summary (2.5), and full content/transcript (1.0), with Porter stemming & 2/3-char prefix index.
     */
    fun searchFts(queryText: String, limit: Int = 50): Map<String, Double> = withDb { conn ->
        val matchExpr = buildFts5MatchQuery(queryText) ?: return@withDb emptyMap()
        val scores = LinkedHashMap<String, Double>()
        try {
            conn.prepare(
                """
                SELECT item_id, -bm25(timeline_fts, 0.0, 4.0, 1.0, 2.5, 3.0) AS rank
                FROM timeline_fts
                WHERE timeline_fts MATCH ?
                ORDER BY bm25(timeline_fts, 0.0, 4.0, 1.0, 2.5, 3.0) ASC
                LIMIT ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, matchExpr)
                stmt.bindLong(2, limit.toLong())
                while (stmt.step()) {
                    val itemId = stmt.getText(0)
                    val rank = stmt.getDouble(1).coerceAtLeast(0.01)
                    scores[itemId] = rank
                }
            }
        } catch (_: Exception) {}
        scores
    }

    fun deleteItem(id: String) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            deleteItemLocked(conn, id)
        }
    }

    fun deleteItems(ids: Collection<String>) = withDb { conn ->
        if (ids.isEmpty()) return@withDb
        inWriteTransactionLocked(conn) {
            for (id in ids) {
                deleteItemLocked(conn, id)
            }
        }
    }

    private fun deleteItemLocked(conn: SQLiteConnection, id: String) {
        conn.prepare("DELETE FROM timeline_chunks WHERE item_id = ?").use { stmt ->
            stmt.bindText(1, id)
            stmt.step()
        }
        conn.prepare("DELETE FROM timeline_fts WHERE item_id = ?").use { stmt ->
            stmt.bindText(1, id)
            stmt.step()
        }
        conn.prepare("DELETE FROM timeline_items WHERE id = ?").use { stmt ->
            stmt.bindText(1, id)
            stmt.step()
        }
        pruneOrphanedSuggestionsForItemLocked(conn, id)
    }

    /**
     * Removes [deletedItemId] from any suggestion's source list; if a suggestion originally cited
     * source captures and all of them have been deleted, remove that orphaned suggestion too.
     */
    private fun pruneOrphanedSuggestionsForItemLocked(conn: SQLiteConnection, deletedItemId: String) {
        val toDelete = ArrayList<String>()
        val toUpdate = ArrayList<Pair<String, String>>()
        conn.prepare("SELECT id, source_item_ids_json FROM timeline_suggestions").use { stmt ->
            while (stmt.step()) {
                val sid = stmt.getText(0)
                val sourcesJson = stmt.getText(1)
                if (!sourcesJson.contains(deletedItemId)) continue
                val sources = runCatching { json.decodeFromString<List<String>>(sourcesJson) }
                    .getOrDefault(emptyList())
                if (deletedItemId !in sources) continue
                val remaining = sources.filterNot { it == deletedItemId }
                if (remaining.isEmpty()) {
                    toDelete.add(sid)
                } else {
                    toUpdate.add(sid to json.encodeToString(remaining))
                }
            }
        }
        for (sid in toDelete) {
            conn.prepare("DELETE FROM timeline_suggestions WHERE id = ?").use { stmt ->
                stmt.bindText(1, sid)
                stmt.step()
            }
        }
        for ((sid, updatedJson) in toUpdate) {
            conn.prepare("UPDATE timeline_suggestions SET source_item_ids_json = ? WHERE id = ?").use { stmt ->
                stmt.bindText(1, updatedJson)
                stmt.bindText(2, sid)
                stmt.step()
            }
        }
    }

    /**
     * Purges all AI-derived content (transcripts/OCR, summaries, tags, signals, vector chunks,
     * and suggestions) so the entire timeline is cleanly re-indexed under a new model.
     */
    fun purgeAllAiIndex() = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.execSQL("DELETE FROM timeline_chunks")
            conn.execSQL("DELETE FROM timeline_suggestions")
            conn.execSQL("DELETE FROM timeline_fts")

            conn.prepare(
                """
                UPDATE timeline_items
                SET content_text = CASE WHEN type = 'TEXT_NOTE' THEN content_text ELSE NULL END,
                    summary = NULL,
                    tags_json = '[]',
                    signals_json = '{}',
                    processing_status = ?,
                    processing_error = NULL,
                    llm_model_sig = NULL,
                    embed_model_sig = NULL,
                    asr_model_sig = NULL,
                    updated_at_ms = ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, ProcessingStatus.NONE.name)
                stmt.bindLong(2, System.currentTimeMillis())
                stmt.step()
            }

            // Re-seed FTS5 with item titles (and original note text for TEXT_NOTE) so text search keeps working immediately
            val seedRows = ArrayList<Triple<String, String, String>>()
            conn.prepare("SELECT id, title, content_text FROM timeline_items").use { stmt ->
                while (stmt.step()) {
                    seedRows.add(Triple(stmt.getText(0), stmt.getText(1), stmt.getTextOrNull(2).orEmpty()))
                }
            }
            conn.prepare(
                "INSERT INTO timeline_fts (item_id, title, content_text, summary, tags_text) VALUES (?, ?, ?, '', '')",
            ).use { stmt ->
                for ((itemId, title, body) in seedRows) {
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindText(1, itemId)
                    stmt.bindText(2, title)
                    stmt.bindText(3, body)
                    stmt.step()
                }
            }
        }
    }

    fun getActiveSuggestions(): List<TimelineSuggestion> = withDb { conn ->
        querySuggestionsLocked(
            conn,
            """
            SELECT id, category, title, detail, time_hint, location_hint, source_item_ids_json, created_at_ms, dismissed, dismissed_at_ms
            FROM timeline_suggestions
            WHERE dismissed = 0
            ORDER BY created_at_ms DESC
            """.trimIndent(),
        )
    }

    fun getHiddenSuggestions(): List<TimelineSuggestion> = withDb { conn ->
        querySuggestionsLocked(
            conn,
            """
            SELECT id, category, title, detail, time_hint, location_hint, source_item_ids_json, created_at_ms, dismissed, dismissed_at_ms
            FROM timeline_suggestions
            WHERE dismissed = 1
            ORDER BY CASE WHEN dismissed_at_ms > 0 THEN dismissed_at_ms ELSE created_at_ms END DESC
            """.trimIndent(),
        )
    }

    fun getAllSuggestions(): List<TimelineSuggestion> = withDb { conn ->
        querySuggestionsLocked(
            conn,
            """
            SELECT id, category, title, detail, time_hint, location_hint, source_item_ids_json, created_at_ms, dismissed, dismissed_at_ms
            FROM timeline_suggestions
            ORDER BY dismissed ASC, created_at_ms DESC
            """.trimIndent(),
        )
    }

    private fun querySuggestionsLocked(conn: SQLiteConnection, sql: String): List<TimelineSuggestion> {
        val result = ArrayList<TimelineSuggestion>()
        conn.prepare(sql).use { stmt ->
            while (stmt.step()) {
                val catName = stmt.getText(1)
                val category = runCatching { SuggestionCategory.valueOf(catName) }
                    .getOrDefault(SuggestionCategory.NOTE)
                val sourcesJson = stmt.getText(6)
                val sources = runCatching { json.decodeFromString<List<String>>(sourcesJson) }
                    .getOrDefault(emptyList())
                val dismissedAtRaw = stmt.getLong(9)
                result.add(
                    TimelineSuggestion(
                        id = stmt.getText(0),
                        category = category,
                        title = stmt.getText(2),
                        detail = stmt.getText(3),
                        timeHint = stmt.getTextOrNull(4),
                        locationHint = stmt.getTextOrNull(5),
                        sourceItemIds = sources,
                        createdAtEpochMs = stmt.getLong(7),
                        dismissed = stmt.getLong(8) != 0L,
                        dismissedAtEpochMs = dismissedAtRaw.takeIf { it > 0L },
                    ),
                )
            }
        }
        return result
    }

    /**
     * Appends/merges newly extracted active (`dismissed = 0`) insights WITHOUT deleting existing
     * active or hidden insights, then enforces the 30-day TTL and active/hidden count ceilings so
     * storage stays cleanly bounded.
     */
    fun addActiveSuggestions(
        suggestions: List<TimelineSuggestion>,
        nowMs: Long = System.currentTimeMillis(),
    ) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.prepare(
                """
                INSERT OR REPLACE INTO timeline_suggestions
                    (id, category, title, detail, time_hint, location_hint, source_item_ids_json, created_at_ms, dismissed, dismissed_at_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 0)
                """.trimIndent(),
            ).use { stmt ->
                for (s in suggestions) {
                    stmt.reset()
                    stmt.clearBindings()
                    stmt.bindText(1, s.id)
                    stmt.bindText(2, s.category.name)
                    stmt.bindText(3, s.title)
                    stmt.bindText(4, s.detail)
                    stmt.bindTextOrNull(5, s.timeHint)
                    stmt.bindTextOrNull(6, s.locationHint)
                    stmt.bindText(7, json.encodeToString(s.sourceItemIds))
                    stmt.bindLong(8, s.createdAtEpochMs)
                    stmt.step()
                }
            }
            pruneSuggestionsLocked(conn, nowMs)
        }
    }

    fun pruneExpiredSuggestions(nowMs: Long = System.currentTimeMillis()) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            pruneSuggestionsLocked(conn, nowMs)
        }
    }

    private fun pruneSuggestionsLocked(conn: SQLiteConnection, nowMs: Long) {
        val cutoffMs = nowMs - SUGGESTION_RETENTION_MS
        conn.prepare(
            """
            DELETE FROM timeline_suggestions
            WHERE (dismissed = 0 AND created_at_ms < ?)
               OR (dismissed = 1 AND (CASE WHEN dismissed_at_ms > 0 THEN dismissed_at_ms ELSE created_at_ms END) < ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, cutoffMs)
            stmt.bindLong(2, cutoffMs)
            stmt.step()
        }

        // Enforce generous ceilings on both active and hidden insights so they never grow infinitely
        conn.prepare(
            """
            DELETE FROM timeline_suggestions
            WHERE dismissed = 0
              AND id NOT IN (
                  SELECT id FROM timeline_suggestions
                  WHERE dismissed = 0
                  ORDER BY created_at_ms DESC
                  LIMIT ?
              )
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, MAX_ACTIVE_SUGGESTIONS.toLong())
            stmt.step()
        }

        conn.prepare(
            """
            DELETE FROM timeline_suggestions
            WHERE dismissed = 1
              AND id NOT IN (
                  SELECT id FROM timeline_suggestions
                  WHERE dismissed = 1
                  ORDER BY CASE WHEN dismissed_at_ms > 0 THEN dismissed_at_ms ELSE created_at_ms END DESC
                  LIMIT ?
              )
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, MAX_HIDDEN_SUGGESTIONS.toLong())
            stmt.step()
        }
    }

    fun dismissSuggestion(id: String, nowMs: Long = System.currentTimeMillis()) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.prepare(
                "UPDATE timeline_suggestions SET dismissed = 1, dismissed_at_ms = ? WHERE id = ?",
            ).use { stmt ->
                stmt.bindLong(1, nowMs)
                stmt.bindText(2, id)
                stmt.step()
            }
            pruneSuggestionsLocked(conn, nowMs)
        }
    }

    fun restoreSuggestion(id: String) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.prepare(
                "UPDATE timeline_suggestions SET dismissed = 0, dismissed_at_ms = 0 WHERE id = ?",
            ).use { stmt ->
                stmt.bindText(1, id)
                stmt.step()
            }
        }
    }

    fun deleteSuggestion(id: String) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.prepare("DELETE FROM timeline_suggestions WHERE id = ?").use { stmt ->
                stmt.bindText(1, id)
                stmt.step()
            }
        }
    }

    fun clearHiddenSuggestions() = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.execSQL("DELETE FROM timeline_suggestions WHERE dismissed = 1")
        }
    }

    fun getAllSavedChats(): List<SavedChat> = withDb { conn ->
        val result = ArrayList<SavedChat>()
        conn.prepare(
            """
            SELECT id, title, created_at_ms, updated_at_ms, turns_json, is_standalone
            FROM saved_chats
            ORDER BY updated_at_ms DESC
            """.trimIndent(),
        ).use { stmt ->
            while (stmt.step()) {
                val turnsJson = stmt.getText(4)
                val turns = runCatching { json.decodeFromString<List<ChatTurn>>(turnsJson) }
                    .getOrDefault(emptyList())
                result.add(
                    SavedChat(
                        id = stmt.getText(0),
                        title = stmt.getText(1),
                        createdAtEpochMs = stmt.getLong(2),
                        updatedAtEpochMs = stmt.getLong(3),
                        turns = turns,
                        isStandalone = stmt.getLong(5) != 0L,
                    ),
                )
            }
        }
        result
    }

    fun upsertSavedChat(chat: SavedChat) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.prepare(
                """
                INSERT OR REPLACE INTO saved_chats (id, title, created_at_ms, updated_at_ms, turns_json, is_standalone)
                VALUES (?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, chat.id)
                stmt.bindText(2, chat.title)
                stmt.bindLong(3, chat.createdAtEpochMs)
                stmt.bindLong(4, chat.updatedAtEpochMs)
                stmt.bindText(5, json.encodeToString(chat.turns))
                stmt.bindLong(6, if (chat.isStandalone) 1L else 0L)
                stmt.step()
            }
        }
    }

    fun deleteSavedChat(id: String) = withDb { conn ->
        inWriteTransactionLocked(conn) {
            conn.prepare("DELETE FROM saved_chats WHERE id = ?").use { stmt ->
                stmt.bindText(1, id)
                stmt.step()
            }
        }
    }

    private fun syncFtsLocked(conn: SQLiteConnection, item: TimelineItem) {
        conn.prepare("DELETE FROM timeline_fts WHERE item_id = ?").use { stmt ->
            stmt.bindText(1, item.id)
            stmt.step()
        }
        conn.prepare(
            """
            INSERT INTO timeline_fts (item_id, title, content_text, summary, tags_text)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, item.id)
            stmt.bindText(2, item.title)
            stmt.bindText(3, item.contentText.orEmpty())
            stmt.bindText(4, item.summary.orEmpty())
            stmt.bindText(5, item.tags.joinToString(" "))
            stmt.step()
        }
    }

    private fun SQLiteStatement.toTimelineItem(): TimelineItem {
        val type = runCatching {
            TimelineItemType.valueOf(getText(1))
        }.getOrDefault(TimelineItemType.VOICE_NOTE)

        val audioMetaJson = getTextOrNull(9)
        val audioMeta = audioMetaJson?.let {
            runCatching { json.decodeFromString<AudioMetadata>(it) }.getOrNull()
        }
        val tagsJson = getText(17)
        val tags = runCatching { json.decodeFromString<List<String>>(tagsJson) }.getOrDefault(emptyList())
        val signalsJson = getText(18)
        val signals = runCatching { json.decodeFromString<ExtractedSignals>(signalsJson) }
            .getOrDefault(ExtractedSignals())
        val status = runCatching {
            ProcessingStatus.valueOf(getText(19))
        }.getOrDefault(ProcessingStatus.NONE)

        return TimelineItem(
            id = getText(0),
            type = type,
            title = getText(2),
            isDefaultTitle = getLong(3) != 0L,
            createdAtEpochMs = getLong(4),
            updatedAtEpochMs = getLong(5),
            audioFileName = getTextOrNull(6),
            durationMs = getLong(7),
            fileSizeBytes = getLong(8),
            audioMeta = audioMeta,
            mediaUri = getTextOrNull(10),
            localImageFileName = getTextOrNull(11),
            thumbFileName = getTextOrNull(12),
            imageWidth = getLong(13).toInt(),
            imageHeight = getLong(14).toInt(),
            contentText = getTextOrNull(15),
            summary = getTextOrNull(16),
            tags = tags,
            signals = signals,
            processingStatus = status,
            processingError = getTextOrNull(20),
            llmModelSignature = getTextOrNull(21),
            embedModelSignature = getTextOrNull(22),
            asrModelSignature = getTextOrNull(23),
        )
    }

    private fun SQLiteStatement.bindTextOrNull(index: Int, value: String?) {
        if (value == null) bindNull(index) else bindText(index, value)
    }

    private fun SQLiteStatement.getTextOrNull(index: Int): String? =
        if (isNull(index)) null else getText(index)

    companion object {
        private const val DB_NAME = "usysnap_timeline.db"
        private const val BUNDLED_FTS5_MIN_VERSION = 3
        private const val DB_VERSION = 4
        const val SUGGESTION_RETENTION_DAYS = 30
        const val SUGGESTION_RETENTION_MS = SUGGESTION_RETENTION_DAYS * 86_400_000L
        const val MAX_ACTIVE_SUGGESTIONS = 50
        const val MAX_HIDDEN_SUGGESTIONS = 100

        private const val SELECT_ALL_ITEMS_SQL = """
            SELECT
                id, type, title, is_default_title, created_at_ms, updated_at_ms,
                audio_file_name, duration_ms, file_size_bytes, audio_meta_json,
                media_uri, local_image_file_name, thumb_file_name, image_width, image_height,
                content_text, summary, tags_json, signals_json,
                processing_status, processing_error, llm_model_sig, embed_model_sig, asr_model_sig
            FROM timeline_items
        """

        private const val UPSERT_ITEM_SQL = """
            INSERT INTO timeline_items (
                id, type, title, is_default_title, created_at_ms, updated_at_ms,
                audio_file_name, duration_ms, file_size_bytes, audio_meta_json,
                media_uri, local_image_file_name, thumb_file_name, image_width, image_height,
                content_text, summary, tags_json, signals_json,
                processing_status, processing_error, llm_model_sig, embed_model_sig, asr_model_sig
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                type = excluded.type,
                title = excluded.title,
                is_default_title = excluded.is_default_title,
                created_at_ms = excluded.created_at_ms,
                updated_at_ms = excluded.updated_at_ms,
                audio_file_name = excluded.audio_file_name,
                duration_ms = excluded.duration_ms,
                file_size_bytes = excluded.file_size_bytes,
                audio_meta_json = excluded.audio_meta_json,
                media_uri = excluded.media_uri,
                local_image_file_name = excluded.local_image_file_name,
                thumb_file_name = excluded.thumb_file_name,
                image_width = excluded.image_width,
                image_height = excluded.image_height,
                content_text = excluded.content_text,
                summary = excluded.summary,
                tags_json = excluded.tags_json,
                signals_json = excluded.signals_json,
                processing_status = excluded.processing_status,
                processing_error = excluded.processing_error,
                llm_model_sig = excluded.llm_model_sig,
                embed_model_sig = excluded.embed_model_sig,
                asr_model_sig = excluded.asr_model_sig
        """

        private val SEARCH_STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "have", "has", "had",
            "was", "were", "are", "been", "being", "will", "would", "could", "should",
            "can", "you", "your", "me", "my", "mine", "our", "we", "they", "them", "their",
            "what", "when", "where", "who", "whom", "which", "why", "how", "did", "does",
            "do", "done", "say", "said", "tell", "told", "about", "into", "onto", "over",
            "under", "some", "any", "all", "just", "very", "there", "here", "then", "than",
            "but", "not", "only", "also", "still", "more", "most", "much", "many", "such",
            "of", "to", "in", "on", "at", "by", "as", "is", "it", "its", "be", "or", "an",
            "if", "so", "no", "up", "out", "off", "saved", "note", "notes", "please",
        )

        /**
         * Extracts normalized content-bearing query terms (filtering conversational stop words
         * whenever non-stop-word terms exist) for lexical fallback scoring.
         */
        internal fun extractSearchTokens(queryText: String): List<String> {
            val all = queryText
                .lowercase()
                .split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.length >= 2 }
                .distinct()
            if (all.isEmpty()) return emptyList()
            val meaningful = all.filterNot { it in SEARCH_STOP_WORDS }
            return if (meaningful.isNotEmpty()) meaningful else all
        }

        /**
         * Builds a safe FTS5 `MATCH` expression from arbitrary user text.
         * Quotes every alphanumeric token so FTS5 operators (`AND`, `OR`, `NOT`, `NEAR`) never
         * cause syntax errors, and appends `*` for fast prefix matching. For longer natural-language
         * questions (> 8 tokens), stop words are filtered first so key nouns/entities are never
         * truncated out of the query.
         */
        internal fun buildFts5MatchQuery(queryText: String): String? {
            val allTokens = queryText
                .lowercase()
                .split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.length >= 2 }
                .distinct()
            if (allTokens.isEmpty()) return null
            val selected = if (allTokens.size > 8) {
                val meaningful = allTokens.filterNot { it in SEARCH_STOP_WORDS }
                (if (meaningful.isNotEmpty()) meaningful else allTokens).take(10)
            } else {
                allTokens
            }
            return selected.joinToString(" OR ") { "\"$it\"*" }
        }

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
