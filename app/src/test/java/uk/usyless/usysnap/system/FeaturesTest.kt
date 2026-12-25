package uk.usyless.usysnap.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.ProcessingStatus
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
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
            llmModelSignature = "gemma-old",
            embedModelSignature = "embed-v1",
        )

        assertTrue(isItemUnindexed(unindexedTextNote, settings, hasGemmaModel = true, hasEmbedModel = true))
        assertFalse(isItemUnindexed(indexedPhoto, settings, hasGemmaModel = true, hasEmbedModel = true))
        assertTrue(isItemUnindexed(staleVoice, settings, hasGemmaModel = true, hasEmbedModel = true))
        assertEquals(
            2,
            countUnindexedItems(
                listOf(unindexedTextNote, indexedPhoto, staleVoice),
                settings,
                hasGemmaModel = true,
                hasEmbedModel = true,
            ),
        )
    }
}
