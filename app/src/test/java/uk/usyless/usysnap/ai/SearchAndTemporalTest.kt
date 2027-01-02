package uk.usyless.usysnap.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.usyless.usysnap.data.DataBackupManager
import uk.usyless.usysnap.data.TimelineDatabase
import java.time.LocalDateTime
import java.time.ZoneId

class SearchAndTemporalTest {

    @Test
    fun searchRouterRoutesKeywordsToDirectAndQuestionsToLlm() {
        assertEquals(ResolvedSearchMode.DIRECT_RESULTS, SearchIntentRouter.route("wifi password"))
        assertEquals(ResolvedSearchMode.DIRECT_RESULTS, SearchIntentRouter.route("dentist"))
        assertEquals(ResolvedSearchMode.DIRECT_RESULTS, SearchIntentRouter.route("tokyo ramen"))

        assertEquals(ResolvedSearchMode.LLM_ANSWER, SearchIntentRouter.route("what did I say about groceries?"))
        assertEquals(ResolvedSearchMode.LLM_ANSWER, SearchIntentRouter.route("where was that restaurant from yesterday"))
        assertEquals(ResolvedSearchMode.LLM_ANSWER, SearchIntentRouter.route("summarize my ideas from this week"))
        assertEquals(ResolvedSearchMode.LLM_ANSWER, SearchIntentRouter.route("did i mention buying a charger"))

        // Explicit overrides always win
        assertEquals(
            ResolvedSearchMode.DIRECT_RESULTS,
            SearchIntentRouter.route("what did I say?", SearchModePreference.TEXT_ONLY),
        )
        assertEquals(
            ResolvedSearchMode.DIRECT_RESULTS,
            SearchIntentRouter.route("what did I say?", SearchModePreference.SEARCH_ONLY),
        )
        assertEquals(
            ResolvedSearchMode.LLM_ANSWER,
            SearchIntentRouter.route("wifi", SearchModePreference.ASK_LLM),
        )
        assertEquals(
            ResolvedSearchMode.STANDALONE_CHAT,
            SearchIntentRouter.route("hello", SearchModePreference.STANDALONE_CHAT),
        )
        assertEquals(
            ResolvedSearchMode.STANDALONE_CHAT,
            SearchIntentRouter.route("what did I say yesterday?", SearchModePreference.STANDALONE_CHAT),
        )
    }

    @Test
    fun temporalAnalyzerDetectsYesterdayWindowAndBoostsMatchingItems() {
        val zone = ZoneId.of("UTC")
        val now = LocalDateTime.of(2026, 12, 24, 15, 0).atZone(zone).toInstant().toEpochMilli()
        val yesterdayNoon = LocalDateTime.of(2026, 12, 23, 12, 0).atZone(zone).toInstant().toEpochMilli()
        val tenDaysAgo = LocalDateTime.of(2026, 12, 14, 12, 0).atZone(zone).toInstant().toEpochMilli()

        val hint = TemporalQueryAnalyzer.analyze("what screenshot did I take yesterday", now, zone)
        assertEquals("Yesterday", hint.label)
        assertTrue(hint.hasWindow)

        val wYesterday = TemporalQueryAnalyzer.computeTemporalWeight(yesterdayNoon, now, hint, false)
        val wOld = TemporalQueryAnalyzer.computeTemporalWeight(tenDaysAgo, now, hint, false)
        assertTrue("Yesterday ($wYesterday) should strongly outrank 10 days ago ($wOld)", wYesterday > wOld * 1.8f)
    }

    @Test
    fun defaultRecencyWeightPrefersNewerItemsWhenScoresTie() {
        val zone = ZoneId.of("UTC")
        val now = LocalDateTime.of(2026, 12, 24, 15, 0).atZone(zone).toInstant().toEpochMilli()
        val today = now - 3_600_000L
        val twoMonthsAgo = now - 60L * 86_400_000L

        val hint = TemporalQueryAnalyzer.analyze("coffee shop", now, zone)
        val wToday = TemporalQueryAnalyzer.computeTemporalWeight(today, now, hint, false)
        val wOld = TemporalQueryAnalyzer.computeTemporalWeight(twoMonthsAgo, now, hint, false)
        assertTrue("Newer item ($wToday) should get gentle boost over older ($wOld)", wToday > wOld)
    }

    @Test
    fun jsonExtractorStripsMarkdownFencesAndProse() {
        val raw = """
            Sure! Here is the structured result:
            ```json
            {"answer": "Buy oat milk", "keyPoints": ["Mentioned at 9am"], "citedIds": ["id-1"]}
            ```
            Hope that helps!
        """.trimIndent()
        val extracted = LlmJsonExtractor.extractObject(raw)
        assertNotNull(extracted)
        assertTrue(extracted!!.startsWith("{"))
        assertTrue(extracted.endsWith("}"))
        assertTrue(extracted.contains("Buy oat milk"))
    }

    @Test
    fun floatVectorBinaryRoundTripAndCosineSimilarity() {
        val raw = floatArrayOf(3f, 4f, 0f)
        val norm = EmbeddingRunner.l2Normalize(raw)
        assertEquals(0.6f, norm[0], 0.0001f)
        assertEquals(0.8f, norm[1], 0.0001f)

        val bytes = TimelineDatabase.encodeFloatArray(norm)
        val decoded = TimelineDatabase.decodeFloatArray(bytes)
        assertEquals(norm.size, decoded.size)
        assertEquals(1.0f, EmbeddingRunner.cosineSimilarity(norm, decoded), 0.0001f)
    }

    @Test
    fun textChunkerSplitsLongTranscriptsWithOverlap() {
        val longText = (1..80).joinToString(" ") { "Sentence number $it about planning the weekend trip." }
        val chunks = TextChunker.chunk(longText, maxChars = 400, overlapChars = 80)
        assertTrue("Expected multiple chunks, got ${chunks.size}", chunks.size >= 5)
        assertTrue(chunks.all { it.length <= 420 })
    }

    @Test
    fun mrlTruncationCuts768To256AndReNormalizesToUnitLength() {
        val raw768 = FloatArray(768) { idx -> if (idx % 2 == 0) 2.5f else -1.5f }
        val truncated = EmbeddingRunner.truncateAndL2Normalize(raw768, EmbeddingRunner.MRL_EMBEDDING_DIM)
        assertEquals(256, truncated.size)
        val selfDot = EmbeddingRunner.cosineSimilarity(truncated, truncated)
        assertEquals(1.0f, selfDot, 0.0002f)
    }

    @Test
    fun pixelBudgetScalingPreservesFindX9ProAspectRatioWithoutUpscaling() {
        // Find X9 Pro native screenshot: 1272 x 2772
        val (embedW, embedH) = TimelineIndexer.computePixelBudgetSize(
            width = 1272,
            height = 2772,
            maxPixels = TimelineIndexer.EMBED_VISION_MAX_PIXELS,
            maxEdgePx = TimelineIndexer.EMBED_VISION_MAX_EDGE_PX,
        )
        assertTrue("Expected width ~544, got $embedW", embedW in 538..550)
        assertTrue("Expected height ~1186, got $embedH", embedH in 1175..1195)
        assertTrue("Expected <= ~646k px", embedW.toLong() * embedH.toLong() <= 646_500L)

        val (ocrW, ocrH) = TimelineIndexer.computePixelBudgetSize(
            width = 1272,
            height = 2772,
            maxPixels = TimelineIndexer.LLM_VISION_MAX_PIXELS,
            maxEdgePx = TimelineIndexer.LLM_VISION_MAX_EDGE_PX,
        )
        assertTrue("Expected crisp OCR width >= 760, got $ocrW", ocrW in 760..780)
        assertEquals(1680, ocrH)

        // Small image must never be upscaled
        val (smallW, smallH) = TimelineIndexer.computePixelBudgetSize(
            width = 400,
            height = 600,
            maxPixels = TimelineIndexer.EMBED_VISION_MAX_PIXELS,
            maxEdgePx = TimelineIndexer.EMBED_VISION_MAX_EDGE_PX,
        )
        assertEquals(400, smallW)
        assertEquals(600, smallH)
    }

    @Test
    fun fts5MatchQueryQuotesReservedOperatorsAndPrefixesTokens() {
        val expr = TimelineDatabase.buildFts5MatchQuery("not working OR near café")
        assertEquals("\"not\"* OR \"working\"* OR \"or\"* OR \"near\"* OR \"café\"*", expr)
        assertEquals(null, TimelineDatabase.buildFts5MatchQuery("a ! ?"))
    }

    @Test
    fun fts5AndSearchTokensPreserveKeywordsInLongNaturalLanguageQuestions() {
        val q = "Can you tell me where I saved my notes about the dentist appointment?"
        val expr = TimelineDatabase.buildFts5MatchQuery(q)
        assertNotNull(expr)
        assertTrue("Expected dentist in FTS5 query: $expr", expr!!.contains("\"dentist\"*"))
        assertTrue("Expected appointment in FTS5 query: $expr", expr.contains("\"appointment\"*"))

        val terms = TimelineDatabase.extractSearchTokens(q)
        assertEquals(listOf("dentist", "appointment"), terms)

        // Stop-word-only queries fall back cleanly instead of returning empty
        val fallbackTerms = TimelineDatabase.extractSearchTokens("where did it go")
        assertTrue(fallbackTerms.isNotEmpty())
    }

    @Test
    fun backupFilenameSanitizerBlocksPathTraversalAndSpecialSegments() {
        assertEquals(
            "snap_20261230_abc123.m4a",
            DataBackupManager.sanitizeSingleSegmentFileName("snap_20261230_abc123.m4a"),
        )
        assertNull(DataBackupManager.sanitizeSingleSegmentFileName(null))
        assertNull(DataBackupManager.sanitizeSingleSegmentFileName(""))
        assertNull(DataBackupManager.sanitizeSingleSegmentFileName("."))
        assertNull(DataBackupManager.sanitizeSingleSegmentFileName(".."))
        assertNull(DataBackupManager.sanitizeSingleSegmentFileName("../../databases/usysnap_timeline.db"))
        assertNull(DataBackupManager.sanitizeSingleSegmentFileName("sub/file.wav"))
        assertNull(DataBackupManager.sanitizeSingleSegmentFileName("sub\\file.wav"))
        assertNull(DataBackupManager.sanitizeSingleSegmentFileName("file\u0000.wav"))
    }

    @Test
    fun visionTokenBudgetClampsToModelCompiledSignatureLimit() {
        // Mobile 440M bundle supports up to 140 vision tokens
        assertEquals(
            140,
            LiteRtModelManager.resolveVisionTokensPerImage(
                supportsVision = true,
                availableBudgets = intArrayOf(70, 140),
                maxBudget = 140,
            ),
        )
        // Larger bundle supporting 280+ picks 280
        assertEquals(
            280,
            LiteRtModelManager.resolveVisionTokensPerImage(
                supportsVision = true,
                availableBudgets = intArrayOf(70, 140, 280, 560),
                maxBudget = 560,
            ),
        )
        // Text-only bundle gets null
        assertEquals(
            null,
            LiteRtModelManager.resolveVisionTokensPerImage(
                supportsVision = false,
                availableBudgets = intArrayOf(140),
                maxBudget = 140,
            ),
        )
    }

    @Test
    fun contextLimitErrorMatcherIgnoresOpenClAndBufferErrors() {
        assertFalse(GemmaSessionRunner.isContextLimitError("CL_INVALID_CONTEXT"))
        assertFalse(GemmaSessionRunner.isContextLimitError("Failed to create OpenCL context on GPU"))
        assertFalse(GemmaSessionRunner.isContextLimitError("EGL context lost"))
        assertFalse(GemmaSessionRunner.isContextLimitError("Tensor bytes exceeds max buffer size of 256MB"))
        assertFalse(GemmaSessionRunner.isContextLimitError("Host allocation limit exceeded"))

        assertTrue(GemmaSessionRunner.isContextLimitError("Input exceeds max_num_tokens (3072)"))
        assertTrue(GemmaSessionRunner.isContextLimitError("KV cache exhausted"))
        assertTrue(GemmaSessionRunner.isContextLimitError("Prompt exceeds context window limit"))
        assertTrue(GemmaSessionRunner.isContextLimitError("Sequence exceeds cache capacity (3072)"))
        assertTrue(GemmaSessionRunner.isContextLimitError("Input (4000) exceeds max sequence length (3072)"))
        assertTrue(GemmaSessionRunner.isContextLimitError("Total vision tokens (including end), which exceeds the maximum allowed 280"))

        val wrapped = RuntimeException("Inference failed", IllegalStateException("Input exceeds max_num_tokens (3072)"))
        assertTrue(GemmaSessionRunner.isContextLimitError(wrapped))
    }

    @Test
    fun jsonExtractorSalvagesTruncatedObjectsCleanly() {
        // Truncated inside string value
        assertEquals(
            """{"title":"Dentist","extractedText":"Friday at 3pm"}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"title":"Dentist","extractedText":"Friday at 3pm"""),
        )
        // Truncated with dangling escape and incomplete unicode escape
        assertEquals(
            """{"title":"Note","summary":"Line 1"}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"title":"Note","summary":"Line 1\"""),
        )
        assertEquals(
            """{"title":"Note","summary":"Cafe"}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"title":"Note","summary":"Cafe\u00"""),
        )
        // Truncated mid-key or after colon or mid-primitive
        assertEquals(
            """{"title":"Grocery List"}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"title":"Grocery List","sum"""),
        )
        assertEquals(
            """{"title":"Grocery List"}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"title":"Grocery List","tags":"""),
        )
        assertEquals(
            """{"title":"Grocery List"}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"title":"Grocery List","done":tr"""),
        )
        // Truncated inside array and nested suggestions list
        assertEquals(
            """{"title":"Receipt","tags":["coffee","blue"]}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"title":"Receipt","tags":["coffee","blue"""),
        )
        assertEquals(
            """{"title":"Receipt","tags":["coffee"]}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"title":"Receipt","tags":["coffee","""),
        )
        assertEquals(
            """{"suggestions":[{"category":"NOTE","title":"A","detail":"B"},{"category":"ACT"}]}""",
            LlmJsonExtractor.salvageTruncatedObject("""{"suggestions":[{"category":"NOTE","title":"A","detail":"B"},{"category":"ACT"""),
        )
        // Unsalvageable / empty stubs return null
        assertNull(LlmJsonExtractor.salvageTruncatedObject("""{"ti"""))
        assertNull(LlmJsonExtractor.salvageTruncatedObject("not json at all"))
    }

    @Test
    fun cpuBackendThreadCountIsConfiguredToSix() {
        assertEquals(6, LiteRtModelManager.CPU_THREAD_COUNT)
    }

    @Test
    fun promptTruncationBoundsLongTextPreservingHeadAndTail() {
        val longText = "START_MARKER " + "x".repeat(8000) + " END_MARKER"
        val bounded = TimelineIndexer.truncateForPrompt(longText, 500)
        assertTrue(bounded.length <= 500)
        assertTrue(bounded.startsWith("START_MARKER"))
        assertTrue(bounded.endsWith("END_MARKER"))
    }

    @Test
    fun embeddingMathSanitizesNonFiniteValues() {
        val nanVec = floatArrayOf(Float.NaN, 1f, 2f)
        val norm = EmbeddingRunner.l2Normalize(nanVec)
        assertTrue(norm.all { it.isFinite() })
        val sim = EmbeddingRunner.cosineSimilarity(floatArrayOf(Float.NaN, 1f), floatArrayOf(1f, 1f))
        assertEquals(0f, sim, 0.0001f)
    }

    @Test
    fun temporalAnalyzerUsesWordBoundariesAndAvoidsFutureWeekdayInversion() {
        val zone = ZoneId.of("UTC")
        // Thursday, Dec 24, 2026
        val now = LocalDateTime.of(2026, 12, 24, 15, 0).atZone(zone).toInstant().toEpochMilli()

        // Substring false positives must NOT trigger temporal hints
        val plastic = TemporalQueryAnalyzer.analyze("plastic bottle prevent residue translated", now, zone)
        assertFalse(plastic.prefersRecent)
        assertFalse(plastic.prefersUpcoming)
        assertNull(plastic.label)

        // Future weekday ("next Friday") must NOT lock onto last Friday's capture window
        val nextFri = TemporalQueryAnalyzer.analyze("dentist next Friday", now, zone)
        assertFalse("next Friday should not create a past capture window", nextFri.hasWindow)
        assertTrue(nextFri.prefersUpcoming)
        assertEquals("Upcoming Friday", nextFri.label)
    }
}
