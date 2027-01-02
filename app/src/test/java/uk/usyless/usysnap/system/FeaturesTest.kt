package uk.usyless.usysnap.system

import android.media.AudioDeviceInfo
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.ModelType
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.usyless.usysnap.ai.InspectedModelInfo
import uk.usyless.usysnap.ai.InspectedModelPayload
import uk.usyless.usysnap.ai.ModelSlot
import uk.usyless.usysnap.ai.ModelStorageManager
import uk.usyless.usysnap.ai.SuggestionDeduplicator
import uk.usyless.usysnap.ai.TimelineIndexer
import uk.usyless.usysnap.audio.AudioDeviceInspector
import uk.usyless.usysnap.audio.InputDeviceCandidate
import java.io.File
import java.nio.file.Files
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.AudioEncodingOption
import uk.usyless.usysnap.data.AudioSourceOption
import uk.usyless.usysnap.data.ProcessingStatus
import uk.usyless.usysnap.data.SuggestionCategory
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
import uk.usyless.usysnap.data.TimelineSuggestion
import uk.usyless.usysnap.data.checkRequiredModels
import uk.usyless.usysnap.data.countUnindexedItems
import uk.usyless.usysnap.data.isItemUnindexed
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class FeaturesTest {

    private val utc = ZoneId.of("UTC")
    // Friday, Dec 25, 2026 at 12:00 UTC
    private val refMs = LocalDateTime.of(2026, 12, 25, 12, 0).atZone(utc).toInstant().toEpochMilli()

    @Test
    fun dateTimeParserHandlesRelativeDatesAndTimes() {
        val tomorrow3pm = DateTimeHintParser.parse("Tomorrow at 3pm", refMs, utc)
        assertNotNull(tomorrow3pm)
        assertFalse(tomorrow3pm!!.isAllDay)
        val start = Instant.ofEpochMilli(tomorrow3pm.beginTimeMs).atZone(utc).toLocalDateTime()
        assertEquals(LocalDateTime.of(2026, 12, 26, 15, 0), start)
        assertEquals(60L * 60_000L, tomorrow3pm.endTimeMs - tomorrow3pm.beginTimeMs)

        val in2Hours = DateTimeHintParser.parse("in 2 hours", refMs, utc)
        assertNotNull(in2Hours)
        assertEquals(refMs + 2L * 3_600_000L, in2Hours!!.beginTimeMs)

        val range = DateTimeHintParser.parse("Dec 28 14:00 - 15:30", refMs, utc)
        assertNotNull(range)
        assertFalse(range!!.isAllDay)
        assertEquals(
            LocalDateTime.of(2026, 12, 28, 14, 0),
            Instant.ofEpochMilli(range.beginTimeMs).atZone(utc).toLocalDateTime(),
        )
        assertEquals(
            LocalDateTime.of(2026, 12, 28, 15, 30),
            Instant.ofEpochMilli(range.endTimeMs).atZone(utc).toLocalDateTime(),
        )
    }

    @Test
    fun dateTimeParserHandlesIsoAndAllDayDates() {
        val iso = DateTimeHintParser.parse("2027-01-10", refMs, utc)
        assertNotNull(iso)
        assertTrue(iso!!.isAllDay)
        assertEquals(
            LocalDateTime.of(2027, 1, 10, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli(),
            iso.beginTimeMs,
        )

        val dayMonth = DateTimeHintParser.parse("28th December at 9:30am", refMs, utc)
        assertNotNull(dayMonth)
        assertFalse(dayMonth!!.isAllDay)
        assertEquals(
            LocalDateTime.of(2026, 12, 28, 9, 30),
            Instant.ofEpochMilli(dayMonth.beginTimeMs).atZone(utc).toLocalDateTime(),
        )

        assertNull(DateTimeHintParser.parse("buy milk and eggs", refMs, utc))
    }

    @Test
    fun dateTimeParserHandlesIsoDateTimeWithTAndDetectsPastEvents() {
        // Reproduces exact bug: "2026-12-29T15:00:00" previously matched ":00:00" (0:00-1:00)
        val isoDateTime = DateTimeHintParser.parse("2026-12-29T15:00:00", refMs, utc)
        assertNotNull(isoDateTime)
        assertFalse(isoDateTime!!.isAllDay)
        assertEquals(
            LocalDateTime.of(2026, 12, 29, 15, 0),
            Instant.ofEpochMilli(isoDateTime.beginTimeMs).atZone(utc).toLocalDateTime(),
        )
        assertEquals(
            LocalDateTime.of(2026, 12, 29, 16, 0),
            Instant.ofEpochMilli(isoDateTime.endTimeMs).atZone(utc).toLocalDateTime(),
        )

        val nowDec30 = LocalDateTime.of(2026, 12, 30, 10, 0).atZone(utc).toInstant().toEpochMilli()
        val capturedDec28 = LocalDateTime.of(2026, 12, 28, 14, 0).atZone(utc).toInstant().toEpochMilli()

        // Capture from Dec 28 saying "tomorrow at 3pm" resolves to Dec 29 15:00 -> PAST on Dec 30
        assertTrue(DateTimeHintParser.isPast("tomorrow at 3pm", referenceEpochMs = capturedDec28, nowMs = nowDec30, zoneId = utc))
        assertTrue(DateTimeHintParser.isPast("2026-12-29T15:00:00", referenceEpochMs = capturedDec28, nowMs = nowDec30, zoneId = utc))
        assertFalse(DateTimeHintParser.isPast("2026-12-31T15:00:00", referenceEpochMs = capturedDec28, nowMs = nowDec30, zoneId = utc))

        // Display formatting converts raw ISO and stale relative hints into readable dates
        assertEquals(
            "Tue, Dec 29 · 15:00",
            DateTimeHintParser.formatDisplayHint("2026-12-29T15:00:00", referenceEpochMs = capturedDec28, nowMs = nowDec30, zoneId = utc),
        )
        assertEquals(
            "Tue, Dec 29 · 15:00",
            DateTimeHintParser.formatDisplayHint("tomorrow at 3pm", referenceEpochMs = capturedDec28, nowMs = nowDec30, zoneId = utc),
        )
    }

    @Test
    fun dateTimeParserHandlesIsoRangesTimezonesNextWeekWeekdayAndBareHours() {
        val london = ZoneId.of("Europe/London")
        val nyc = ZoneId.of("America/New_York")

        // 1. ISO time range must NOT eat "-17:30" as a negative timezone offset
        val isoRange = DateTimeHintParser.parse("2026-12-29 15:00-17:30", refMs, utc)
        assertNotNull(isoRange)
        assertTrue(isoRange!!.hasExplicitEndTime)
        assertEquals(
            LocalDateTime.of(2026, 12, 29, 15, 0),
            Instant.ofEpochMilli(isoRange.beginTimeMs).atZone(utc).toLocalDateTime(),
        )
        assertEquals(
            LocalDateTime.of(2026, 12, 29, 17, 30),
            Instant.ofEpochMilli(isoRange.endTimeMs).atZone(utc).toLocalDateTime(),
        )
        assertEquals(
            "Tue, Dec 29 · 15:00–17:30",
            DateTimeHintParser.formatDisplayHint("2026-12-29 15:00-17:30", referenceEpochMs = refMs, nowMs = refMs, zoneId = utc),
        )

        // 2. ISO explicit UTC 'Z' and offset '-05:00' convert to target zone instead of discarding offset
        val isoUtc = DateTimeHintParser.parse("2026-12-29T15:00:00Z", refMs, nyc)
        assertNotNull(isoUtc)
        assertEquals(
            LocalDateTime.of(2026, 12, 29, 10, 0),
            Instant.ofEpochMilli(isoUtc!!.beginTimeMs).atZone(nyc).toLocalDateTime(),
        )
        val isoOffset = DateTimeHintParser.parse("2026-12-29T10:00:00-05:00", refMs, london)
        assertNotNull(isoOffset)
        assertEquals(
            LocalDateTime.of(2026, 12, 29, 15, 0),
            Instant.ofEpochMilli(isoOffset!!.beginTimeMs).atZone(london).toLocalDateTime(),
        )

        // 3. "next week Monday" from Fri Dec 25 -> Mon Dec 28 (NOT Fri Jan 1)
        val nextWeekMon = DateTimeHintParser.parse("next week Monday at 10am", refMs, utc)
        assertNotNull(nextWeekMon)
        assertEquals(
            LocalDateTime.of(2026, 12, 28, 10, 0),
            Instant.ofEpochMilli(nextWeekMon!!.beginTimeMs).atZone(utc).toLocalDateTime(),
        )

        // 4. Bare hour expressions ("tonight at 8", "tomorrow at 3")
        val tonight8 = DateTimeHintParser.parse("tonight at 8", refMs, utc)
        assertNotNull(tonight8)
        assertEquals(
            LocalDateTime.of(2026, 12, 25, 20, 0),
            Instant.ofEpochMilli(tonight8!!.beginTimeMs).atZone(utc).toLocalDateTime(),
        )
        val tomorrow3 = DateTimeHintParser.parse("tomorrow at 3", refMs, utc)
        assertNotNull(tomorrow3)
        assertEquals(
            LocalDateTime.of(2026, 12, 26, 15, 0),
            Instant.ofEpochMilli(tomorrow3!!.beginTimeMs).atZone(utc).toLocalDateTime(),
        )
    }

    @Test
    fun reminderSchedulerRequiresAllThreeMandatoryModels() {
        assertFalse(IndexingReminderScheduler.hasConfiguredModel(AppSettings()))
        val gemmaTmp = File.createTempFile("usysnap-gemma-", ".litertlm")
        val embedTmp = File.createTempFile("usysnap-embed-vision-440m-", ".litertlm")
        val textOnlyEmbedTmp = File.createTempFile("embeddinggemma-2-text-270m-", ".litertlm")
        val parakeetTmp = File.createTempFile("usysnap-parakeet-", ".tflite")
        try {
            // Partial model sets are not ready
            assertFalse(IndexingReminderScheduler.hasConfiguredModel(AppSettings(gemmaModelPath = gemmaTmp.absolutePath)))
            assertFalse(
                IndexingReminderScheduler.hasConfiguredModel(
                    AppSettings(
                        gemmaModelPath = gemmaTmp.absolutePath,
                        embeddingModelPath = embedTmp.absolutePath,
                    ),
                ),
            )
            // Text-only EmbeddingGemma 2 is rejected even when all 3 paths exist
            val textOnlyStatus = checkRequiredModels(
                AppSettings(
                    gemmaModelPath = gemmaTmp.absolutePath,
                    embeddingModelPath = textOnlyEmbedTmp.absolutePath,
                    embeddingModelName = "embeddinggemma-2-text-270m.litertlm",
                    parakeetModelPath = parakeetTmp.absolutePath,
                ),
            )
            assertTrue(textOnlyStatus.embedMissingVision)
            assertFalse(textOnlyStatus.allReady)

            // All 3 models present with Text + Vision EmbeddingGemma 2 -> ready
            val fullSettings = AppSettings(
                gemmaModelPath = gemmaTmp.absolutePath,
                embeddingModelPath = embedTmp.absolutePath,
                embeddingModelName = "embeddinggemma-2-text-vision-440m_MT6993_FP16SAFE.litertlm",
                parakeetModelPath = parakeetTmp.absolutePath,
            )
            assertTrue(IndexingReminderScheduler.hasConfiguredModel(fullSettings))
            assertTrue(checkRequiredModels(fullSettings).allReady)
        } finally {
            gemmaTmp.delete()
            embedTmp.delete()
            textOnlyEmbedTmp.delete()
            parakeetTmp.delete()
        }
    }

    @Test
    fun reminderHourGateDefaultNoonToMidnightWorks() {
        // Default: 12:00 to 00:00 allows hours 12..23 and blocks 0..11
        for (h in 0..11) {
            assertFalse("Hour $h should be blocked for 12..0", IndexingReminderScheduler.isWithinAllowedHours(h, 12, 0))
        }
        for (h in 12..23) {
            assertTrue("Hour $h should be allowed for 12..0", IndexingReminderScheduler.isWithinAllowedHours(h, 12, 0))
        }

        // Daytime 9..21
        assertFalse(IndexingReminderScheduler.isWithinAllowedHours(8, 9, 21))
        assertTrue(IndexingReminderScheduler.isWithinAllowedHours(9, 9, 21))
        assertTrue(IndexingReminderScheduler.isWithinAllowedHours(20, 9, 21))
        assertFalse(IndexingReminderScheduler.isWithinAllowedHours(21, 9, 21))

        // Overnight wrap 22..6
        assertTrue(IndexingReminderScheduler.isWithinAllowedHours(23, 22, 6))
        assertTrue(IndexingReminderScheduler.isWithinAllowedHours(2, 22, 6))
        assertFalse(IndexingReminderScheduler.isWithinAllowedHours(6, 22, 6))
        assertFalse(IndexingReminderScheduler.isWithinAllowedHours(15, 22, 6))

        // Equal start/end means 24h always allowed
        assertTrue(IndexingReminderScheduler.isWithinAllowedHours(3, 0, 0))
    }

    @Test
    fun reminderNextTriggerRespectsHourlyGateWithoutQuietHourWakeups() {
        // 14:00 + 4h = 18:00 (inside 12..0) -> stays 18:00 same day
        val at14 = LocalDateTime.of(2026, 12, 25, 14, 0).atZone(utc).toInstant().toEpochMilli()
        val next1 = IndexingReminderScheduler.computeNextTriggerEpochMs(at14, 4, 12, 0, utc)
        assertEquals(
            LocalDateTime.of(2026, 12, 25, 18, 0),
            Instant.ofEpochMilli(next1).atZone(utc).toLocalDateTime(),
        )

        // 22:00 + 4h = 02:00 (blocked by 12..0) -> advances directly to 12:00 next day
        val at22 = LocalDateTime.of(2026, 12, 25, 22, 0).atZone(utc).toInstant().toEpochMilli()
        val next2 = IndexingReminderScheduler.computeNextTriggerEpochMs(at22, 4, 12, 0, utc)
        assertEquals(
            LocalDateTime.of(2026, 12, 26, 12, 0),
            Instant.ofEpochMilli(next2).atZone(utc).toLocalDateTime(),
        )

        // 06:00 + 4h = 10:00 (blocked by 12..0) -> advances to 12:00 same day
        val at06 = LocalDateTime.of(2026, 12, 25, 6, 0).atZone(utc).toInstant().toEpochMilli()
        val next3 = IndexingReminderScheduler.computeNextTriggerEpochMs(at06, 4, 12, 0, utc)
        assertEquals(
            LocalDateTime.of(2026, 12, 25, 12, 0),
            Instant.ofEpochMilli(next3).atZone(utc).toLocalDateTime(),
        )
    }

    @Test
    fun unindexedCountTracksTextNotesPhotosAndModelSignatureChanges() {
        val settings = AppSettings(
            gemmaModelSignature = "gemma-v1",
            embeddingModelSignature = "embed-v1",
            parakeetModelSignature = "parakeet-v1",
        )
        val unindexedTextNote = TimelineItem(
            id = "note-1",
            type = TimelineItemType.TEXT_NOTE,
            title = "Note · Dec 25, 12:00",
            createdAtEpochMs = refMs,
            contentText = "Dentist tomorrow at 3pm",
            processingStatus = ProcessingStatus.NONE,
        )
        val indexedPhoto = TimelineItem(
            id = "photo-1",
            type = TimelineItemType.PHOTO,
            title = "Coffee receipt",
            createdAtEpochMs = refMs,
            localImageFileName = "photo_1.jpg",
            contentText = "Latte $5",
            summary = "Coffee shop receipt",
            processingStatus = ProcessingStatus.COMPLETED,
            llmModelSignature = "gemma-v1",
            embedModelSignature = "embed-v1",
        )
        val staleVoice = TimelineItem(
            id = "voice-1",
            type = TimelineItemType.VOICE_NOTE,
            title = "Old note",
            createdAtEpochMs = refMs,
            contentText = "Hello",
            processingStatus = ProcessingStatus.COMPLETED,
            llmModelSignature = "gemma-v1",
            embedModelSignature = "embed-v1",
            asrModelSignature = "parakeet-old",
        )
        val indexedVoice = TimelineItem(
            id = "voice-2",
            type = TimelineItemType.VOICE_NOTE,
            title = "Fresh note",
            createdAtEpochMs = refMs,
            contentText = "Hello world.",
            processingStatus = ProcessingStatus.COMPLETED,
            llmModelSignature = "gemma-v1",
            embedModelSignature = "embed-v1",
            asrModelSignature = "parakeet-v1",
        )

        assertTrue(isItemUnindexed(unindexedTextNote, settings, hasGemmaModel = true, hasEmbedModel = true, hasParakeetModel = true))
        assertFalse(isItemUnindexed(indexedPhoto, settings, hasGemmaModel = true, hasEmbedModel = true, hasParakeetModel = true))
        assertTrue(isItemUnindexed(staleVoice, settings, hasGemmaModel = true, hasEmbedModel = true, hasParakeetModel = true))
        assertFalse(isItemUnindexed(indexedVoice, settings, hasGemmaModel = true, hasEmbedModel = true, hasParakeetModel = true))
        assertEquals(
            2,
            countUnindexedItems(
                listOf(unindexedTextNote, indexedPhoto, staleVoice, indexedVoice),
                settings,
                hasGemmaModel = true,
                hasEmbedModel = true,
                hasParakeetModel = true,
            ),
        )
    }

    @Test
    fun recommendedEmbeddingModelUsesMt6993NpuDefault() {
        val recommended = ModelStorageManager.EMBEDDING_DOWNLOAD_LINKS.first()
        assertEquals(
            "https://huggingface.co/usyless/embeddinggemma-2-mt6993-npu/resolve/main/embeddinggemma-2-text-vision-440m_MT6993_FP16SAFE.litertlm?download=true",
            recommended.url,
        )
        assertEquals(
            "https://huggingface.co/usyless/embeddinggemma-2-mt6993-npu/blob/main/embeddinggemma-2-text-vision-440m_MT6993_FP16SAFE.litertlm",
            recommended.repoUrl,
        )

        assertTrue(
            ModelStorageManager.prefersNpuBackend(
                "embeddinggemma-2-text-vision-440m_MT6993_FP16SAFE.litertlm",
            ),
        )
        assertTrue(
            ModelStorageManager.prefersNpuBackend(
                "custom-embedding.litertlm",
                listOf(BackendType.NPU, BackendType.CPU),
            ),
        )
        assertFalse(
            ModelStorageManager.prefersNpuBackend(
                "embeddinggemma-2-text-vision-440m.litertlm",
                listOf(BackendType.GPU, BackendType.CPU),
            ),
        )
    }

    @Test
    fun suggestionDeduplicatorSuppressesHiddenAndAllowsDistinctTopics() {
        val hidden = listOf(
            TimelineSuggestion(
                id = "h1",
                category = SuggestionCategory.ACTION_ITEM,
                title = "Call dentist about cleaning",
                detail = "Follow up with Dr. Smith for Tuesday teeth cleaning appointment.",
                sourceItemIds = listOf("item-1"),
                createdAtEpochMs = refMs,
                dismissed = true,
                dismissedAtEpochMs = refMs + 1000L,
            ),
        )

        val exactRepeat = TimelineSuggestion(
            id = "c1",
            category = SuggestionCategory.ACTION_ITEM,
            title = "Call dentist about cleaning!",
            detail = "Book dental appointment.",
            sourceItemIds = listOf("item-1"),
            createdAtEpochMs = refMs + 2000L,
        )
        val rephrasedSameSource = TimelineSuggestion(
            id = "c2",
            category = SuggestionCategory.ACTION_ITEM,
            title = "Book teeth cleaning",
            detail = "Follow up with Dr. Smith on Tuesday for appointment.",
            sourceItemIds = listOf("item-1"),
            createdAtEpochMs = refMs + 2000L,
        )
        val distinctSameSource = TimelineSuggestion(
            id = "c3",
            category = SuggestionCategory.ACTION_ITEM,
            title = "Buy weekend groceries",
            detail = "Pick up milk and vegetables for Saturday dinner.",
            sourceItemIds = listOf("item-1"),
            createdAtEpochMs = refMs + 2000L,
        )
        val duplicateInBatch = TimelineSuggestion(
            id = "c4",
            category = SuggestionCategory.ACTION_ITEM,
            title = "Buy weekend groceries",
            detail = "Get milk and vegetables.",
            sourceItemIds = listOf("item-1"),
            createdAtEpochMs = refMs + 2000L,
        )

        val filtered = SuggestionDeduplicator.filterFreshSuggestions(
            candidates = listOf(exactRepeat, rephrasedSameSource, distinctSameSource, duplicateInBatch),
            existing = hidden,
        )
        assertEquals(listOf("c3"), filtered.map { it.id })

        // Verify 10+ distinct new insights are all retained (no artificial 5-item cap)
        val manyDistinct = (1..10).map { i ->
            TimelineSuggestion(
                id = "new-$i",
                category = SuggestionCategory.ACTION_ITEM,
                title = "Task number $i for project alpha$i",
                detail = "Complete unique deliverable $i before Friday deadline.",
                sourceItemIds = listOf("src-$i"),
                createdAtEpochMs = refMs + i * 1000L,
            )
        }
        val keptAll = SuggestionDeduplicator.filterFreshSuggestions(
            candidates = manyDistinct,
            existing = hidden,
        )
        assertEquals(10, keptAll.size)
    }

    @Test
    fun textOnlyEmbedderSkipsVisualMediaWithoutTextToPreventRetryLoop() {
        val rawScreenshot = TimelineItem(
            id = "shot-1",
            type = TimelineItemType.SCREENSHOT,
            title = "Screenshot · Dec 25, 12:00",
            createdAtEpochMs = refMs,
            localImageFileName = "shot_1.png",
            contentText = null,
            processingStatus = ProcessingStatus.NONE,
        )
        val rawPhoto = TimelineItem(
            id = "photo-1",
            type = TimelineItemType.PHOTO,
            title = "Photo · Dec 25, 12:01",
            createdAtEpochMs = refMs + 1000L,
            localImageFileName = "photo_1.jpg",
            contentText = "",
            processingStatus = ProcessingStatus.NONE,
        )
        val textNote = TimelineItem(
            id = "note-1",
            type = TimelineItemType.TEXT_NOTE,
            title = "Grocery list",
            createdAtEpochMs = refMs + 2000L,
            contentText = "Buy milk and eggs",
            processingStatus = ProcessingStatus.NONE,
        )
        val ocrScreenshot = TimelineItem(
            id = "shot-ocr",
            type = TimelineItemType.SCREENSHOT,
            title = "Receipt",
            createdAtEpochMs = refMs + 3000L,
            localImageFileName = "shot_ocr.png",
            contentText = "Total $12.50",
            processingStatus = ProcessingStatus.QUEUED,
        )
        val completedVisual = TimelineItem(
            id = "shot-done",
            type = TimelineItemType.SCREENSHOT,
            title = "Already embedded",
            createdAtEpochMs = refMs + 4000L,
            localImageFileName = "shot_done.png",
            contentText = null,
            processingStatus = ProcessingStatus.COMPLETED,
            embedModelSignature = "embed-vision-440m",
        )

        val all = listOf(rawScreenshot, rawPhoto, textNote, ocrScreenshot, completedVisual)

        // Text-only EmbeddingGemma 2 (270M): skip screenshots/photos that lack extracted text
        val textOnlySelection = TimelineIndexer.selectItemsNeedingEmbedding(
            items = all,
            embedModelSignature = "embed-270m",
            embedSupportsVision = false,
        )
        assertEquals(listOf("note-1", "shot-ocr"), textOnlySelection.map { it.id })

        // Vision-capable EmbeddingGemma 2 (440M/740M): include screenshots/photos even without Gemma 4 OCR
        val visionSelection = TimelineIndexer.selectItemsNeedingEmbedding(
            items = all,
            embedModelSignature = "embed-vision-440m",
            embedSupportsVision = true,
        )
        assertEquals(listOf("shot-1", "photo-1", "note-1", "shot-ocr"), visionSelection.map { it.id })

        // Completed visual capture without OCR text is still considered unindexed under the 3-model architecture
        val embedOnlySettings = AppSettings(embeddingModelSignature = "embed-vision-440m")
        assertTrue(isItemUnindexed(completedVisual, embedOnlySettings, hasGemmaModel = true, hasEmbedModel = true, hasParakeetModel = true))
    }

    @Test
    fun inspectedModelPayloadRoundTripsForPersistentCaching() {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val original = InspectedModelInfo(
            file = File("/data/user/0/uk.usyless.usysnap/files/models/embeddinggemma2__440m.litertlm"),
            displayName = "440m.litertlm",
            fileSizeBytes = 517_000_000L,
            signature = "abc123def456",
            modelType = ModelType.EMBEDDING,
            supportsText = true,
            supportsVision = true,
            supportsAudio = false,
            embeddingDimension = 768,
            textBackends = listOf(BackendType.NPU, BackendType.CPU),
        )
        val encoded = json.encodeToString(InspectedModelPayload.from(original))
        val decoded = json.decodeFromString<InspectedModelPayload>(encoded).toDomain()
        assertEquals(original, decoded)
    }

    @Test
    fun swapStagedModelPreservesPreviousModelWhenRenameFails() {
        val dir = Files.createTempDirectory("usysnap-model-swap-test").toFile()
        try {
            // Case 1: Different filename — previous model stays untouched when rename fails
            val oldModel = File(dir, "gemma4__old.litertlm").apply { writeText("old-weights") }
            val otherSlot = File(dir, "embeddinggemma2__keep.litertlm").apply { writeText("embed-weights") }
            val stagedDiff = File(dir, "gemma4__importing.tmp").apply { writeText("new-weights") }

            val diffFailure = runCatching {
                ModelStorageManager.swapStagedModelIntoSlot(
                    modelsDir = dir,
                    stagedFile = stagedDiff,
                    slot = ModelSlot.GEMMA_LLM,
                    finalDisplayName = "new.litertlm",
                    renameFile = { _, _ -> false },
                )
            }
            assertTrue(diffFailure.isFailure)
            assertTrue("Previous model must remain after failed rename", oldModel.exists())
            assertEquals("old-weights", oldModel.readText())
            assertFalse("Staged tmp should be cleaned up on failure", stagedDiff.exists())
            assertTrue(otherSlot.exists())

            // Case 2: Same filename — previous model is restored from backup when staged rename fails
            val stagedSame = File(dir, "gemma4__importing.tmp").apply { writeText("replacement-weights") }
            val sameFailure = runCatching {
                ModelStorageManager.swapStagedModelIntoSlot(
                    modelsDir = dir,
                    stagedFile = stagedSame,
                    slot = ModelSlot.GEMMA_LLM,
                    finalDisplayName = "old.litertlm",
                    renameFile = { src, dst ->
                        if (src == stagedSame) false else src.renameTo(dst)
                    },
                )
            }
            assertTrue(sameFailure.isFailure)
            assertTrue("Same-name previous model must be restored on failure", oldModel.exists())
            assertEquals("old-weights", oldModel.readText())
            assertFalse(stagedSame.exists())

            // Case 3: Successful replacement swaps in new file and removes older file for same slot only
            val stagedOk = File(dir, "gemma4__importing.tmp").apply { writeText("v2-weights") }
            val target = ModelStorageManager.swapStagedModelIntoSlot(
                modelsDir = dir,
                stagedFile = stagedOk,
                slot = ModelSlot.GEMMA_LLM,
                finalDisplayName = "v2.litertlm",
            )
            assertTrue(target.exists())
            assertEquals("gemma4__v2.litertlm", target.name)
            assertEquals("v2-weights", target.readText())
            assertFalse("Older model in same slot should be deleted after success", oldModel.exists())
            assertTrue("Model in other slot must remain untouched", otherSlot.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun defaultAudioSettingsUseVoiceRecognitionAac256AndPreferExternalOff() {
        val defaults = AppSettings()
        assertEquals(AudioSourceOption.VOICE_RECOGNITION, defaults.audioSource)
        assertEquals(AudioEncodingOption.AAC_256, defaults.encoding)
        assertFalse(defaults.preferExternalMicrophone)
        assertNull(defaults.preferredInputDeviceId)
    }

    @Test
    fun preferExternalMicrophoneSelectsExternalWhenConnectedAndFallsBackOtherwise() {
        val builtInBottom = InputDeviceCandidate(id = 1, type = AudioDeviceInfo.TYPE_BUILTIN_MIC)
        val builtInBack = InputDeviceCandidate(id = 2, type = AudioDeviceInfo.TYPE_BUILTIN_MIC)
        val telephony = InputDeviceCandidate(id = 3, type = AudioDeviceInfo.TYPE_TELEPHONY)
        val btSco = InputDeviceCandidate(id = 4, type = AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        val bleHeadset = InputDeviceCandidate(id = 5, type = AudioDeviceInfo.TYPE_BLE_HEADSET)
        val wiredHeadset = InputDeviceCandidate(id = 6, type = AudioDeviceInfo.TYPE_WIRED_HEADSET)
        val usbMic = InputDeviceCandidate(id = 7, type = AudioDeviceInfo.TYPE_USB_DEVICE)
        val usbHeadset = InputDeviceCandidate(id = 8, type = AudioDeviceInfo.TYPE_USB_HEADSET)

        assertFalse(AudioDeviceInspector.isExternalInputDeviceType(AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertFalse(AudioDeviceInspector.isExternalInputDeviceType(AudioDeviceInfo.TYPE_TELEPHONY))
        assertFalse(AudioDeviceInspector.isExternalInputDeviceType(AudioDeviceInfo.TYPE_REMOTE_SUBMIX))
        assertTrue(AudioDeviceInspector.isExternalInputDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertTrue(AudioDeviceInspector.isExternalInputDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertTrue(AudioDeviceInspector.isExternalInputDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertTrue(AudioDeviceInspector.isExternalInputDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertTrue(AudioDeviceInspector.isExternalInputDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))

        val internalOnly = listOf(builtInBottom, builtInBack, telephony)
        val withBtAndUsb = listOf(builtInBottom, telephony, btSco, bleHeadset, wiredHeadset, usbMic, usbHeadset)

        // preferExternal = false -> uses explicit selection or null (Auto) even if external devices exist
        assertNull(
            AudioDeviceInspector.selectPreferredInputDeviceId(withBtAndUsb, preferredInputDeviceId = null, preferExternal = false),
        )
        assertEquals(
            builtInBottom.id,
            AudioDeviceInspector.selectPreferredInputDeviceId(withBtAndUsb, preferredInputDeviceId = builtInBottom.id, preferExternal = false),
        )

        // preferExternal = true, no external connected -> falls back to default (Auto -> null, or explicit built-in)
        assertNull(
            AudioDeviceInspector.selectPreferredInputDeviceId(internalOnly, preferredInputDeviceId = null, preferExternal = true),
        )
        assertEquals(
            builtInBack.id,
            AudioDeviceInspector.selectPreferredInputDeviceId(internalOnly, preferredInputDeviceId = builtInBack.id, preferExternal = true),
        )

        // preferExternal = true, external connected -> overrides Auto and built-in selection by priority
        assertEquals(
            usbHeadset.id,
            AudioDeviceInspector.selectPreferredInputDeviceId(withBtAndUsb, preferredInputDeviceId = null, preferExternal = true),
        )
        assertEquals(
            usbHeadset.id,
            AudioDeviceInspector.selectPreferredInputDeviceId(withBtAndUsb, preferredInputDeviceId = builtInBottom.id, preferExternal = true),
        )
        assertEquals(
            wiredHeadset.id,
            AudioDeviceInspector.selectPreferredInputDeviceId(
                listOf(builtInBottom, btSco, bleHeadset, wiredHeadset),
                preferredInputDeviceId = builtInBottom.id,
                preferExternal = true,
            ),
        )
        assertEquals(
            bleHeadset.id,
            AudioDeviceInspector.selectPreferredInputDeviceId(
                listOf(builtInBottom, btSco, bleHeadset),
                preferredInputDeviceId = builtInBottom.id,
                preferExternal = true,
            ),
        )
        assertEquals(
            btSco.id,
            AudioDeviceInspector.selectPreferredInputDeviceId(
                listOf(builtInBottom, btSco),
                preferredInputDeviceId = builtInBottom.id,
                preferExternal = true,
            ),
        )

        // preferExternal = true with an explicit connected external mic -> respects that explicit external mic
        assertEquals(
            bleHeadset.id,
            AudioDeviceInspector.selectPreferredInputDeviceId(withBtAndUsb, preferredInputDeviceId = bleHeadset.id, preferExternal = true),
        )
    }
}
