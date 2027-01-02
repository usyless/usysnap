package uk.usyless.usysnap.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.TimelineDatabase
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineRepository
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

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
    val contextTokensUsed: Int = 0,
    val contextMaxTokens: Int = LiteRtModelManager.UNIFIED_MAX_TOKENS,
    val contextLimitReached: Boolean = false,
)

@Serializable
private data class StructuredAnswerDto(
    val answer: String = "",
    val keyPoints: List<String> = emptyList(),
    val datesOrTimes: List<String> = emptyList(),
    val locations: List<String> = emptyList(),
    val cited: List<Int> = emptyList(),
)

/**
 * Time-aware hybrid search & multi-turn Mind Space Q&A engine.
 *
 * Enforces strict single-model execution via [LiteRtModelManager]:
 * - Direct semantic search: Loads text-only EmbeddingGemma 2 (skips vision encoder) and keeps it
 *   temporarily warm for rapid refinements until idle timeout / backgrounding.
 * - Mind Space Q&A (turn 1 / cold): Loads text-only EmbeddingGemma 2 → embeds query → UNLOADS
 *   EmbeddingGemma 2 → loads text-only Gemma 4 E4B → generates structured JSON answer, keeping
 *   Gemma 4 + the conversation's KV cache warm for instant follow-up questions.
 * - Mind Space Q&A (warm follow-up): Reuses the live Gemma 4 KV-cached conversation with zero
 *   model swaps, augmenting with instant SQLite FTS5 matches if the follow-up mentions new entries.
 */
class TimelineSearchEngine(
    private val repository: TimelineRepository,
    private val modelManager: LiteRtModelManager,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    suspend fun search(
        rawQuery: String,
        settings: AppSettings,
        modePreference: SearchModePreference = SearchModePreference.AUTO,
        chatSessionId: String? = null,
        priorTurns: List<ChatTurnContextWire> = emptyList(),
        onProgress: (String) -> Unit = {},
    ): TimelineSearchResult = withContext(Dispatchers.IO) {
        val query = rawQuery.trim()
        val isFollowUp = priorTurns.isNotEmpty()
        val resolvedMode = when {
            modePreference == SearchModePreference.STANDALONE_CHAT -> ResolvedSearchMode.STANDALONE_CHAT
            isFollowUp -> ResolvedSearchMode.LLM_ANSWER
            else -> SearchIntentRouter.route(query, modePreference)
        }
        if (query.isEmpty()) {
            return@withContext TimelineSearchResult(
                query = "",
                mode = ResolvedSearchMode.DIRECT_RESULTS,
                hits = emptyList(),
            )
        }

        if (resolvedMode == ResolvedSearchMode.STANDALONE_CHAT) {
            return@withContext runStandaloneChat(
                query = query,
                settings = settings,
                chatSessionId = chatSessionId,
                priorTurns = priorTurns,
                onProgress = onProgress,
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

        currentCoroutineContext().ensureActive()

        // 1. Fast FTS5 lexical match (0 ms, never touches AI models)
        onProgress("Searching timeline…")
        val ftsRaw = repository.searchFts(query, limit = 60)
        val maxFts = ftsRaw.values.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
        val lexicalScores = HashMap<String, Float>()
        ftsRaw.forEach { (id, rank) ->
            lexicalScores[id] = (rank / maxFts).toFloat().coerceIn(0f, 1f)
        }

        // Direct substring boost for unindexed titles / exact phrases (stop-word filtered so
        // conversational questions don't dilute exact keyword matches below threshold)
        val queryLower = query.lowercase()
        val queryTerms = TimelineDatabase.extractSearchTokens(query)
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

        currentCoroutineContext().ensureActive()

        // Check whether Gemma 4 already has a live KV-cached conversation for this follow-up.
        // Keeping Gemma 4 warm avoids a multi-second model swap to EmbeddingGemma 2 and back.
        val effectiveSessionId = chatSessionId ?: UUID.randomUUID().toString()
        val canUseWarmKvFollowUp = resolvedMode == ResolvedSearchMode.LLM_ANSWER &&
            isFollowUp &&
            modelManager.hasWarmChatSession(effectiveSessionId)

        // 2. Semantic embedding search (text-only EmbeddingGemma 2 — skips SigLIP vision encoder!)
        val embedPath = settings.embeddingModelPath?.takeIf { File(it).exists() }
        val embedSig = settings.embeddingModelSignature
        val storedChunks = if (!canUseWarmKvFollowUp && embedPath != null && !embedSig.isNullOrBlank()) {
            repository.loadAllChunks(embedSig)
        } else {
            emptyList()
        }

        val semanticScores = HashMap<String, Float>()
        val bestSnippets = HashMap<String, String>()
        var usedSemantic = false

        if (!canUseWarmKvFollowUp && embedPath != null && storedChunks.isNotEmpty()) {
            onProgress("Embedding query with EmbeddingGemma 2…")
            val queryVector = try {
                modelManager.withEmbeddingModel(
                    modelPath = embedPath,
                    preferredBackend = settings.embeddingBackend,
                    reason = "Embedding search query",
                    requireVision = false,
                    // Keep warm after DIRECT_RESULTS; unload immediately before loading Gemma 4 for LLM_ANSWER
                    unloadAfter = resolvedMode == ResolvedSearchMode.LLM_ANSWER,
                ) { embedder ->
                    currentCoroutineContext().ensureActive()
                    embedder.embedQuery(query)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Embedding query failed; falling back to FTS5 lexical search", t)
                null
            }

            if (queryVector != null && queryVector.isNotEmpty()) {
                usedSemantic = true
                for (chunk in storedChunks) {
                    val sim = EmbeddingRunner.cosineSimilarity(queryVector, chunk.embedding)
                    if (!sim.isFinite()) continue
                    val prev = semanticScores[chunk.itemId]
                    if (prev == null || sim > prev) {
                        semanticScores[chunk.itemId] = sim
                        bestSnippets[chunk.itemId] = chunk.chunkText
                    }
                }
            }
        }

        currentCoroutineContext().ensureActive()

        // 3. Fuse semantic + lexical + temporal relevance
        val scoredHits = allItems.mapNotNull { item ->
            val rawSem = semanticScores[item.id] ?: 0f
            val sem = if (rawSem.isFinite()) rawSem.coerceAtLeast(0f) else 0f
            val rawLex = lexicalScores[item.id] ?: 0f
            val lex = if (rawLex.isFinite()) rawLex.coerceAtLeast(0f) else 0f
            val baseRelevance = if (usedSemantic) {
                (sem * 0.72f) + (lex * 0.28f)
            } else {
                lex
            }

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

            if (!effectiveBase.isFinite() || effectiveBase < minThreshold) {
                null
            } else {
                val timeWeight = TemporalQueryAnalyzer.computeTemporalWeight(
                    itemEpochMs = item.createdAtEpochMs,
                    nowEpochMs = nowMs,
                    hint = temporalHint,
                    hasDateOrTimeSignals = item.signals.datesOrTimes.isNotEmpty(),
                )
                val finalScore = effectiveBase * timeWeight
                if (!finalScore.isFinite()) {
                    null
                } else {
                    ScoredTimelineHit(
                        item = item,
                        score = finalScore,
                        bestSnippet = bestSnippets[item.id] ?: item.summary ?: item.contentText?.take(220),
                    )
                }
            }
        }.sortedByDescending { it.score }

        if (resolvedMode == ResolvedSearchMode.DIRECT_RESULTS) {
            val note = when {
                scoredHits.isEmpty() && allItems.none { it.isIndexed } ->
                    "No indexed entries yet. Tap Index at the top of Timeline to transcribe & embed your captures."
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

        val nowLabel = FULL_TIME_FORMAT.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()))
        val priorCitedItems = priorTurns
            .flatMap { it.citedItemIds }
            .distinct()
            .mapNotNull { itemsById[it] }

        // Build citation numbering & prompt for either warm KV follow-up or fresh/resumed chat
        val citationIndexToItem = LinkedHashMap<Int, TimelineItem>()
        val llmPrompt: String

        if (canUseWarmKvFollowUp) {
            val existingMap = modelManager.warmChatItemMapping(effectiveSessionId)
            existingMap.forEach { (num, id) ->
                itemsById[id]?.let { citationIndexToItem[num] = it }
            }
            val alreadyIncludedIds = existingMap.values.toSet()
            val newHits = scoredHits
                .filter { it.item.id !in alreadyIncludedIds && !it.item.contentText.isNullOrBlank() }
                .take(3)

            var nextNum = (citationIndexToItem.keys.maxOrNull() ?: 0) + 1
            val newlyAddedMap = LinkedHashMap<Int, String>()
            val newEntriesBuilder = StringBuilder()
            for (hit in newHits) {
                val entry = formatCaptureEntry(nextNum, hit.item, hit.bestSnippet, maxBodyChars = 420)
                if (newEntriesBuilder.isNotEmpty() &&
                    newEntriesBuilder.length + entry.length + 2 > MAX_FOLLOWUP_ENTRIES_CHARS
                ) {
                    break
                }
                val num = nextNum++
                citationIndexToItem[num] = hit.item
                newlyAddedMap[num] = hit.item.id
                if (newEntriesBuilder.isNotEmpty()) newEntriesBuilder.append("\n\n")
                newEntriesBuilder.append(entry)
            }
            val newEntriesBlock = newEntriesBuilder.toString()
            if (newlyAddedMap.isNotEmpty()) {
                modelManager.registerWarmChatItems(effectiveSessionId, newlyAddedMap)
            }

            val boundedQuery = query.take(MAX_CHAT_QUERY_CHARS)
            llmPrompt = buildString {
                append("Now: ").append(nowLabel).append('.')
                temporalHint.label?.let { append(" Time focus: ").append(it).append('.') }
                append("\nFollow-up question: \"").append(boundedQuery).append("\"\n")
                if (newEntriesBlock.isNotBlank()) {
                    append("\nAdditional matching entries:\n").append(newEntriesBlock).append('\n')
                }
                append("\nAnswer directly using our conversation and the numbered entries. Compact JSON only:\n")
                append(JSON_SCHEMA_HINT)
            }
        } else {
            val combinedHits = LinkedHashMap<String, ScoredTimelineHit>()
            scoredHits.take(6).forEach { combinedHits[it.item.id] = it }
            // Preserve previously cited captures when resuming a saved/cold chat
            for (cited in priorCitedItems) {
                if (combinedHits.size >= 8) break
                if (cited.id !in combinedHits) {
                    combinedHits[cited.id] = ScoredTimelineHit(
                        item = cited,
                        score = 0.25f,
                        bestSnippet = cited.summary ?: cited.contentText?.take(220),
                    )
                }
            }
            val contextHits = combinedHits.values.toList().ifEmpty {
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
                        answer = "None of your timeline entries have been indexed yet. Run Index at the top of the Timeline so Gemma 4 can read your voice notes and screenshots.",
                    ),
                )
            }

            val historyBlock = buildBoundedHistoryBlock(
                priorTurns = priorTurns,
                maxTurns = 4,
                maxUserChars = 200,
                maxAssistantChars = 320,
                maxTotalChars = MAX_CHAT_HISTORY_CHARS,
            )

            val contextBudgetChars = (MAX_CHAT_TOTAL_CONTEXT_CHARS - historyBlock.length)
                .coerceAtLeast(1_600)
            val perEntryBodyCap = if (contextHits.size >= 6) 380 else 500
            val contextBuilder = StringBuilder()
            contextHits.forEachIndexed { idx, hit ->
                val num = idx + 1
                val entry = formatCaptureEntry(num, hit.item, hit.bestSnippet, maxBodyChars = perEntryBodyCap)
                if (contextBuilder.isNotEmpty() &&
                    contextBuilder.length + entry.length + 2 > contextBudgetChars
                ) {
                    return@forEachIndexed
                }
                citationIndexToItem[num] = hit.item
                if (contextBuilder.isNotEmpty()) contextBuilder.append("\n\n")
                contextBuilder.append(entry)
            }
            val contextBlock = contextBuilder.toString()

            val boundedQuery = query.take(MAX_CHAT_QUERY_CHARS)
            llmPrompt = buildString {
                append("Now: ").append(nowLabel).append('.')
                temporalHint.label?.let { append(" Time focus: ").append(it).append('.') }
                if (historyBlock.isNotBlank()) {
                    append("\n\nPrevious conversation:\n").append(historyBlock)
                }
                append("\n\nRelevant entries:\n").append(contextBlock)
                append("\n\nQuestion: \"").append(boundedQuery).append("\"\n")
                append("Answer directly using ONLY the entries and conversation above, paying attention to capture timestamps. If not present, say so. Never suggest external apps.\n")
                append("Compact JSON only:\n")
                append(JSON_SCHEMA_HINT)
            }
        }

        onProgress(
            if (canUseWarmKvFollowUp) {
                "Continuing with warm Gemma 4 E4B…"
            } else {
                "Thinking with Gemma 4 E4B (${settings.gemmaBackend.label})…"
            },
        )

        val genResult = try {
            modelManager.withGemmaLlm(
                modelPath = gemmaPath,
                preferredBackend = settings.gemmaBackend,
                reason = "Answering Mind Space query",
                requireVision = false,
                maxNumTokens = LiteRtModelManager.CHAT_MAX_TOKENS,
                // Keep Gemma 4 + KV cache temporarily warm for follow-up questions!
                unloadAfter = false,
            ) { gemma ->
                currentCoroutineContext().ensureActive()
                val res = gemma.generateInChatSession(
                    sessionId = effectiveSessionId,
                    prompt = llmPrompt,
                    systemInstruction = CHAT_SYSTEM_INSTRUCTION,
                    maxOutputTokens = LiteRtModelManager.CHAT_MAX_OUTPUT_TOKENS,
                    temperature = 0.2,
                    forceReset = !canUseWarmKvFollowUp,
                )
                if (!canUseWarmKvFollowUp && !res.abortedBeforeSend) {
                    modelManager.registerWarmChatItems(
                        effectiveSessionId,
                        citationIndexToItem.mapValues { it.value.id },
                    )
                }
                res
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Log.e(TAG, "Gemma 4 answer generation failed", err)
            return@withContext TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.DIRECT_RESULTS,
                temporalLabel = temporalHint.label,
                usedSemanticSearch = usedSemantic,
                hits = scoredHits.take(20),
                statusNote = "Gemma 4 error: ${err.message ?: err.javaClass.simpleName}",
            )
        }

        if (genResult.abortedBeforeSend && genResult.contextLimitReached) {
            return@withContext TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.LLM_ANSWER,
                temporalLabel = temporalHint.label,
                usedSemanticSearch = usedSemantic,
                hits = scoredHits.take(20),
                structuredAnswer = null,
                statusNote = "This chat reached the ${genResult.maxNumTokens}-token context limit. Start a new chat to continue.",
                contextTokensUsed = genResult.tokenCount,
                contextMaxTokens = genResult.maxNumTokens,
                contextLimitReached = true,
            )
        }

        val rawResponse = genResult.text
        val parsed = runCatching {
            val jsonText = LlmJsonExtractor.extractObject(rawResponse) ?: rawResponse
            json.decodeFromString<StructuredAnswerDto>(jsonText)
        }.getOrNull() ?: LlmJsonExtractor.salvageTruncatedObject(rawResponse)?.let { salvaged ->
            runCatching { json.decodeFromString<StructuredAnswerDto>(salvaged) }.getOrNull()
        }

        val fallbackCited = scoredHits.take(3).map { it.item }
            .ifEmpty { citationIndexToItem.values.take(3).toList() }

        val structured = if (parsed != null && parsed.answer.isNotBlank()) {
            val cited = parsed.cited
                .mapNotNull { num -> citationIndexToItem[num] }
                .distinctBy { it.id }
                .ifEmpty { fallbackCited }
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
                citedItems = fallbackCited,
            )
        }

        TimelineSearchResult(
            query = query,
            mode = ResolvedSearchMode.LLM_ANSWER,
            temporalLabel = temporalHint.label,
            usedSemanticSearch = usedSemantic,
            hits = scoredHits.take(20),
            structuredAnswer = structured,
            statusNote = null,
            contextTokensUsed = genResult.tokenCount,
            contextMaxTokens = genResult.maxNumTokens,
            contextLimitReached = genResult.contextLimitReached,
        )
    }

    private suspend fun runStandaloneChat(
        query: String,
        settings: AppSettings,
        chatSessionId: String?,
        priorTurns: List<ChatTurnContextWire>,
        onProgress: (String) -> Unit,
    ): TimelineSearchResult {
        val gemmaPath = settings.gemmaModelPath?.takeIf { File(it).exists() }
        if (gemmaPath == null) {
            return TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.STANDALONE_CHAT,
                statusNote = "Add Gemma 4 E4B in Settings to use Standalone chat.",
            )
        }

        currentCoroutineContext().ensureActive()

        val isFollowUp = priorTurns.isNotEmpty()
        val effectiveSessionId = chatSessionId ?: UUID.randomUUID().toString()
        val canUseWarmKvFollowUp = isFollowUp && modelManager.hasWarmChatSession(effectiveSessionId)

        val boundedQuery = query.take(MAX_STANDALONE_QUERY_CHARS)
        val llmPrompt = if (canUseWarmKvFollowUp || priorTurns.isEmpty()) {
            boundedQuery
        } else {
            val historyBlock = buildBoundedHistoryBlock(
                priorTurns = priorTurns,
                maxTurns = 6,
                maxUserChars = 280,
                maxAssistantChars = 480,
                maxTotalChars = MAX_STANDALONE_HISTORY_CHARS,
            )
            if (historyBlock.isBlank()) {
                boundedQuery
            } else {
                "Previous conversation:\n$historyBlock\n\nUser: $boundedQuery"
            }
        }

        onProgress(
            if (canUseWarmKvFollowUp) {
                "Continuing with warm Gemma 4 E4B…"
            } else {
                "Chatting with Gemma 4 E4B (${settings.gemmaBackend.label})…"
            },
        )

        val genResult = try {
            modelManager.withGemmaLlm(
                modelPath = gemmaPath,
                preferredBackend = settings.gemmaBackend,
                reason = "Standalone Gemma 4 chat",
                requireVision = false,
                maxNumTokens = LiteRtModelManager.CHAT_MAX_TOKENS,
                // Keep Gemma 4 + KV cache temporarily warm for follow-up turns
                unloadAfter = false,
            ) { gemma ->
                currentCoroutineContext().ensureActive()
                gemma.generateInChatSession(
                    sessionId = effectiveSessionId,
                    prompt = llmPrompt,
                    systemInstruction = STANDALONE_SYSTEM_INSTRUCTION,
                    maxOutputTokens = LiteRtModelManager.CHAT_MAX_OUTPUT_TOKENS,
                    temperature = 0.6,
                    forceReset = !canUseWarmKvFollowUp,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Log.e(TAG, "Standalone Gemma 4 chat failed", err)
            return TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.STANDALONE_CHAT,
                statusNote = "Gemma 4 error: ${err.message ?: err.javaClass.simpleName}",
            )
        }

        if (genResult.abortedBeforeSend && genResult.contextLimitReached) {
            return TimelineSearchResult(
                query = query,
                mode = ResolvedSearchMode.STANDALONE_CHAT,
                structuredAnswer = null,
                statusNote = "This chat reached the ${genResult.maxNumTokens}-token context limit. Start a new chat to continue.",
                contextTokensUsed = genResult.tokenCount,
                contextMaxTokens = genResult.maxNumTokens,
                contextLimitReached = true,
            )
        }

        val answerText = genResult.text.ifBlank { "No response generated." }
        return TimelineSearchResult(
            query = query,
            mode = ResolvedSearchMode.STANDALONE_CHAT,
            structuredAnswer = StructuredMindAnswer(answer = answerText),
            statusNote = null,
            contextTokensUsed = genResult.tokenCount,
            contextMaxTokens = genResult.maxNumTokens,
            contextLimitReached = genResult.contextLimitReached,
        )
    }

    private fun formatCaptureEntry(
        num: Int,
        item: TimelineItem,
        fallbackSnippet: String?,
        maxBodyChars: Int = 500,
    ): String {
        val stamp = FULL_TIME_FORMAT.format(
            Instant.ofEpochMilli(item.createdAtEpochMs).atZone(ZoneId.systemDefault()),
        )
        val kindTag = when (item.type) {
            uk.usyless.usysnap.data.TimelineItemType.VOICE_NOTE -> "Voice"
            uk.usyless.usysnap.data.TimelineItemType.SCREENSHOT -> "Shot"
            uk.usyless.usysnap.data.TimelineItemType.PHOTO -> "Photo"
            uk.usyless.usysnap.data.TimelineItemType.TEXT_NOTE -> "Note"
        }
        val body = (item.contentText ?: fallbackSnippet).orEmpty().take(maxBodyChars)
        return buildString {
            append("[$num] $kindTag ($stamp): ${item.title.take(80)}")
            if (!item.summary.isNullOrBlank()) append("\nSummary: ${item.summary.take(160)}")
            if (body.isNotBlank()) append("\nContent: $body")
        }
    }

    private fun buildBoundedHistoryBlock(
        priorTurns: List<ChatTurnContextWire>,
        maxTurns: Int,
        maxUserChars: Int,
        maxAssistantChars: Int,
        maxTotalChars: Int,
    ): String {
        if (priorTurns.isEmpty()) return ""
        val selected = ArrayList<String>()
        var usedChars = 0
        for (turn in priorTurns.takeLast(maxTurns).asReversed()) {
            val formatted = "User: ${turn.userQuery.take(maxUserChars)}\nAssistant: ${turn.answer.take(maxAssistantChars)}"
            if (selected.isNotEmpty() && usedChars + formatted.length + 1 > maxTotalChars) {
                break
            }
            selected.add(formatted)
            usedChars += formatted.length + 1
        }
        return selected.asReversed().joinToString("\n")
    }

    companion object {
        private const val TAG = "TimelineSearchEngine"
        private const val MAX_CHAT_TOTAL_CONTEXT_CHARS = 4_800
        private const val MAX_CHAT_HISTORY_CHARS = 1_400
        private const val MAX_FOLLOWUP_ENTRIES_CHARS = 1_800
        private const val MAX_CHAT_QUERY_CHARS = 1_200
        private const val MAX_STANDALONE_HISTORY_CHARS = 3_200
        private const val MAX_STANDALONE_QUERY_CHARS = 2_000
        private const val CHAT_SYSTEM_INSTRUCTION =
            "You are UsySnap Mind Space, a private offline assistant. Output compact valid JSON only with integer entry numbers in cited."
        private const val STANDALONE_SYSTEM_INSTRUCTION =
            "You are Gemma, a helpful, concise offline AI assistant. Answer naturally and clearly in plain text."
        private const val JSON_SCHEMA_HINT =
            """{"answer":"1-3 sentences","keyPoints":["short facts"],"datesOrTimes":[],"locations":[],"cited":[1]}"""
        private val FULL_TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("EEE, MMM d, yyyy 'at' HH:mm")
    }
}
