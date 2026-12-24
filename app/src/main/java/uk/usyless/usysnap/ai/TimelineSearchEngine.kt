package uk.usyless.usysnap.ai

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineRepository
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class ScoredTimelineHit(
    val item: TimelineItem,
    val score: Float,
    val bestSnippet: String?,
)

data class StructuredMindAnswer(
    val answer: String,
    val keyPoints: List<String> = emptyList(),
    val datesOrTimes: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val citedItems: List<TimelineItem> = emptyList(),
)

data class TimelineSearchResult(
    val query: String,
    val mode: ResolvedSearchMode,
    val temporalLabel: String? = null,
    val usedSemanticSearch: Boolean = false,
    val hits: List<ScoredTimelineHit> = emptyList(),
    val structuredAnswer: StructuredMindAnswer? = null,
    val statusNote: String? = null,
)

@Serializable
private data class StructuredAnswerDto(
    val answer: String = "",
    val keyPoints: List<String> = emptyList(),
    val datesOrTimes: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val citedIds: List<String> = emptyList(),
)

/**
 * Time-aware hybrid search & Mind Space Q&A engine.
 *
 * Enforces strict single-model execution via [LiteRtModelManager]:
 * - Step 1 (optional): Load EmbeddingGemma 2 → embed query → score chunks → UNLOAD EmbeddingGemma 2.
 * - Step 2 (only when routed to LLM_ANSWER): Load Gemma 4 E4B → synthesize structured JSON answer → UNLOAD Gemma 4 E4B.
 */
class TimelineSearchEngine(
    private val repository: TimelineRepository,
    private val modelManager: LiteRtModelManager,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun search(
        rawQuery: String,
        settings: AppSettings,
        modePreference: SearchModePreference = SearchModePreference.AUTO,
        onProgress: (String) -> Unit = {},
    ): TimelineSearchResult = withContext(Dispatchers.IO) {
        val query = rawQuery.trim()
        val resolvedMode = SearchIntentRouter.route(query, modePreference)
        if (query.isEmpty()) {
            return@withContext TimelineSearchResult(
                query = "",
                mode = ResolvedSearchMode.DIRECT_RESULTS,
                hits = emptyList(),
            )
        }

        val nowMs = System.currentTimeMillis()
        val temporalHint = TemporalQueryAnalyzer.analyze(query, nowMs)
        val allItems = repository.items.value
        val itemsById = allItems.associateBy { it.id }

        if (allItems.isEmpty()) {
            return@withContext TimelineSearchResult(
                query = query,
                mode = resolvedMode,
                temporalLabel = temporalHint.label,
                hits = emptyList(),
                statusNote = "Your timeline is empty. Capture a voice note or screenshot with the Snap Key first.",
            )
        }

        // 1. Fast FTS5 lexical match
        onProgress("Searching timeline…")
        val ftsRaw = repository.searchFts(query, limit = 60)
        val maxFts = ftsRaw.values.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
        val lexicalScores = HashMap<String, Float>()
        ftsRaw.forEach { (id, rank) ->
            lexicalScores[id] = (rank / maxFts).toFloat().coerceIn(0f, 1f)
        }

        // Direct substring boost for unindexed titles / exact phrases
        val queryLower = query.lowercase()
        val queryTerms = queryLower.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }
        for (item in allItems) {
            val haystack = buildString {
                append(item.title).append(' ')
                append(item.summary.orEmpty()).append(' ')
                append(item.contentText.orEmpty()).append(' ')
                append(item.tags.joinToString(" "))
            }.lowercase()
            val directHit = if (haystack.contains(queryLower)) {
                0.85f
            } else if (queryTerms.isNotEmpty()) {
                val matched = queryTerms.count { haystack.contains(it) }
                (matched.toFloat() / queryTerms.size.toFloat()) * 0.65f
            } else {
                0f
            }
            if (directHit > (lexicalScores[item.id] ?: 0f)) {
                lexicalScores[item.id] = directHit
            }
        }

        // 2. Semantic embedding search (EmbeddingGemma 2 loaded alone, then immediately unloaded!)
        val embedPath = settings.embeddingModelPath?.takeIf { File(it).exists() }
        val embedSig = settings.embeddingModelSignature
        val storedChunks = if (embedPath != null && !embedSig.isNullOrBlank()) {
            repository.loadAllChunks(embedSig)
        } else {
            emptyList()
        }

        val semanticScores = HashMap<String, Float>()
        val bestSnippets = HashMap<String, String>()
        var usedSemantic = false

        if (embedPath != null && storedChunks.isNotEmpty()) {
            onProgress("Embedding query with EmbeddingGemma 2…")
            val queryVector = runCatching {
                modelManager.withEmbeddingModel(
                    modelPath = embedPath,
                    preferredBackend = settings.embeddingBackend,
                    reason = "Embedding search query",
                    unloadAfter = true,
                ) { embedder ->
                    embedder.embedQuery(query)
                }
            }.onFailure {
                Log.w(TAG, "Embedding query failed; falling back to FTS5 lexical search", it)
            }.getOrNull()

            if (queryVector != null && queryVector.isNotEmpty()) {
                usedSemantic = true
                for (chunk in storedChunks) {
                    val sim = EmbeddingRunner.cosineSimilarity(queryVector, chunk.embedding)
                    val prev = semanticScores[chunk.itemId]
                    if (prev == null || sim > prev) {
                        semanticScores[chunk.itemId] = sim
                        bestSnippets[chunk.itemId] = chunk.chunkText
                    }
                }
            }
        }

        // 3. Fuse semantic + lexical + temporal relevance
        val scoredHits = allItems.mapNotNull { item ->
            val sem = (semanticScores[item.id] ?: 0f).coerceAtLeast(0f)
            val lex = (lexicalScores[item.id] ?: 0f).coerceAtLeast(0f)
            val baseRelevance = if (usedSemantic) {
                // Semantic similarity carries primary weight, with lexical match boosting exact hits
                (sem * 0.72f) + (lex * 0.28f)
            } else {
                lex
            }

            // If user explicitly asked for a time window (e.g. "today" or "yesterday") with generic phrasing,
            // still include items inside that time window for LLM synthesis.
            val insideExplicitWindow = temporalHint.hasWindow &&
                item.createdAtEpochMs >= (temporalHint.windowStartMs ?: Long.MIN_VALUE) &&
                item.createdAtEpochMs <= (temporalHint.windowEndMs ?: Long.MAX_VALUE)

            val effectiveBase = if (insideExplicitWindow) {
                maxOf(baseRelevance, 0.28f)
            } else {
                baseRelevance
            }

            val minThreshold = when {
                insideExplicitWindow -> 0.10f
                usedSemantic -> 0.22f
                else -> 0.15f
            }

            if (effectiveBase < minThreshold) {
                null
            } else {
                val timeWeight = TemporalQueryAnalyzer.computeTemporalWeight(
                    itemEpochMs = item.createdAtEpochMs,
                    nowEpochMs = nowMs,
                    hint = temporalHint,
                    hasDateOrTimeSignals = item.signals.datesOrTimes.isNotEmpty(),
                )
                ScoredTimelineHit(
                    item = item,
                    score = effectiveBase * timeWeight,
                    bestSnippet = bestSnippets[item.id] ?: item.summary ?: item.contentText?.take(220),
                )
            }
        }.sortedByDescending { it.score }

        if (resolvedMode == ResolvedSearchMode.DIRECT_RESULTS) {
            val note = when {
                scoredHits.isEmpty() && allItems.none { it.isIndexed } ->
                    "No indexed entries yet. Tap Index Now at the top of Timeline to transcribe & embed your captures."
                !usedSemantic && embedPath == null ->
                    "Showing fast text matches. Add EmbeddingGemma 2 in Settings for semantic search."
                else -> null
            }
            return@withContext TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.DIRECT_RESULTS,
                temporalLabel = temporalHint.label,
                usedSemanticSearch = usedSemantic,
                hits = scoredHits.take(30),
                statusNote = note,
            )
        }

        // 4. LLM Structured Mind Space Answer (EmbeddingGemma 2 is ALREADY unloaded!)
        val gemmaPath = settings.gemmaModelPath?.takeIf { File(it).exists() }
        if (gemmaPath == null) {
            return@withContext TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.DIRECT_RESULTS,
                temporalLabel = temporalHint.label,
                usedSemanticSearch = usedSemantic,
                hits = scoredHits.take(20),
                statusNote = "Add Gemma 4 E4B in Settings to get structured Mind Space answers.",
            )
        }

        // If retrieval returned nothing, pass the most recent indexed items (or window items) so Gemma can still answer honestly
        val contextHits = scoredHits.take(6).ifEmpty {
            allItems
                .filter { !it.contentText.isNullOrBlank() }
                .take(5)
                .map { ScoredTimelineHit(it, 0.1f, it.summary ?: it.contentText?.take(220)) }
        }

        if (contextHits.isEmpty()) {
            return@withContext TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.LLM_ANSWER,
                temporalLabel = temporalHint.label,
                usedSemanticSearch = usedSemantic,
                hits = emptyList(),
                structuredAnswer = StructuredMindAnswer(
                    answer = "None of your timeline entries have been indexed yet. Run Index Now at the top of the Timeline so Gemma 4 can read your voice notes and screenshots.",
                ),
            )
        }

        onProgress("Thinking with Gemma 4 E4B (${settings.gemmaBackend.label})…")
        val nowLabel = FULL_TIME_FORMAT.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()))
        val contextBlock = contextHits.joinToString("\n\n") { hit ->
            val item = hit.item
            val stamp = FULL_TIME_FORMAT.format(
                Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
            )
            val body = (item.contentText ?: hit.bestSnippet).orEmpty().take(750)
            """
            [ID: ${item.id}]
            Type: ${if (item.isVoiceNote) "Voice Note" else "Screenshot"}
            Captured: $stamp
            Title: ${item.title}
            Summary: ${item.summary.orEmpty()}
            Content: $body
            """.trimIndent()
        }

        val llmPrompt = """
            Current local date and time: $nowLabel.
            ${temporalHint.label?.let { "User time focus: $it." }.orEmpty()}

            User question: "$query"

            Relevant timeline entries (ordered by relevance & time):
            $contextBlock

            Answer the user's question directly and accurately using ONLY the timeline entries above. Pay careful attention to capture timestamps relative to the current date/time. If the entries do not contain the answer, say so clearly. Do NOT suggest calling external apps or setting system alarms/timers.

            Respond ONLY with valid JSON matching this schema:
            {
              "answer": "clear, direct 1-3 sentence answer",
              "keyPoints": ["concise bullet points of supporting facts"],
              "datesOrTimes": ["relevant dates or times mentioned, if any"],
              "locations": ["relevant places or addresses mentioned, if any"],
              "citedIds": ["exact IDs from [ID: ...] that support this answer"]
            }
        """.trimIndent()

        val rawResponse = runCatching {
            modelManager.withGemmaLlm(
                modelPath = gemmaPath,
                preferredBackend = settings.gemmaBackend,
                reason = "Answering Mind Space query",
                unloadAfter = true,
            ) { gemma ->
                gemma.generateText(
                    prompt = llmPrompt,
                    systemInstruction = "You are UsySnap Mind Space, a private offline personal memory assistant. Always return strict JSON.",
                    maxOutputTokens = 640,
                    temperature = 0.2,
                )
            }
        }.onFailure {
            Log.e(TAG, "Gemma 4 answer generation failed", it)
        }.getOrElse { err ->
            return@withContext TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.DIRECT_RESULTS,
                temporalLabel = temporalHint.label,
                usedSemanticSearch = usedSemantic,
                hits = scoredHits.take(20),
                statusNote = "Gemma 4 error: ${err.message ?: err.javaClass.simpleName}",
            )
        }

        val parsed = runCatching {
            val jsonText = LlmJsonExtractor.extractObject(rawResponse) ?: rawResponse
            json.decodeFromString<StructuredAnswerDto>(jsonText)
        }.getOrNull()

        val structured = if (parsed != null && parsed.answer.isNotBlank()) {
            val cited = parsed.citedIds.mapNotNull { itemsById[it] }.ifEmpty {
                contextHits.take(3).map { it.item }
            }
            StructuredMindAnswer(
                answer = parsed.answer.trim(),
                keyPoints = parsed.keyPoints.map { it.trim() }.filter { it.isNotEmpty() },
                datesOrTimes = parsed.datesOrTimes.map { it.trim() }.filter { it.isNotEmpty() },
                locations = parsed.locations.map { it.trim() }.filter { it.isNotEmpty() },
                citedItems = cited,
            )
        } else {
            StructuredMindAnswer(
                answer = rawResponse.ifBlank { "No answer generated." },
                citedItems = contextHits.take(3).map { it.item },
            )
        }

        TimelineSearchResult(
            query = query,
            mode = ResolvedSearchMode.LLM_ANSWER,
            temporalLabel = temporalHint.label,
            usedSemanticSearch = usedSemantic,
            hits = scoredHits.take(20),
            structuredAnswer = structured,
        )
    }

    companion object {
        private const val TAG = "TimelineSearchEngine"
        private val FULL_TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("EEE, MMM d, yyyy 'at' HH:mm")
    }
}
