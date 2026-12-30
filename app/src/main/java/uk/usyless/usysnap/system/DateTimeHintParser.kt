package uk.usyless.usysnap.system

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Month
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

data class ParsedDateTimeRange(
    val beginTimeMs: Long,
    val endTimeMs: Long,
    val isAllDay: Boolean,
    val hasExplicitEndTime: Boolean = false,
)

/**
 * Lightweight, offline natural-language date/time parser for AI-extracted `timeHint` and
 * `datesOrTimes` strings (e.g. "Tomorrow at 3pm", "Fri Dec 25, 14:30", "2026-12-28 10:00",
 * "next Monday", "tonight at 8", "in 2 hours") to pre-fill Android Calendar intents.
 */
object DateTimeHintParser {

    // Matches ISO-8601 date+time with optional seconds/fraction and explicit timezone offset.
    // Negative "-HH:MM" is only captured as a timezone when seconds were provided (e.g. "T15:00:00-05:00")
    // so time ranges like "2026-12-29 15:00-17:30" or "2026-12-29T15:00-17:30" are NOT misparsed as offsets.
    private val ISO_DATE_TIME_REGEX = Regex(
        """\b(\d{4})-(\d{1,2})-(\d{1,2})([T\s]+)([01]?\d|2[0-3]):([0-5]\d)(?::([0-5]\d))?(?:\.\d+)?(Z|\+(?:0\d|1[0-4]):?[0-5]\d|-(?:0\d|1[0-4])[0-5]\d|-(?:0\d|1[0-2]):[0-5]\d)?""",
        RegexOption.IGNORE_CASE,
    )
    private val ISO_DATE_REGEX = Regex("""\b(\d{4})-(\d{1,2})-(\d{1,2})\b""")
    private val MONTH_DAY_REGEX = Regex(
        """\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\s+(\d{1,2})(?:st|nd|rd|th)?(?:,?\s*(\d{4}))?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val DAY_MONTH_REGEX = Regex(
        """\b(\d{1,2})(?:st|nd|rd|th)?\s+(?:of\s+)?(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)(?:,?\s*(\d{4}))?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SLASH_DATE_REGEX = Regex("""\b(\d{1,2})/(\d{1,2})(?:/(\d{2,4}))?\b""")
    private val IN_DURATION_REGEX = Regex(
        """\bin\s+(\d+)\s+(min(?:ute)?s?|hours?|hrs?|days?|weeks?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TIME_12H_REGEX = Regex("""\b(1[0-2]|0?[1-9])(?::([0-5]\d))?\s*(am|pm)\b""", RegexOption.IGNORE_CASE)
    private val TIME_24H_REGEX = Regex("""(?<![:\d])([01]?\d|2[0-3]):([0-5]\d)(?::([0-5]\d))?(?![:\d])""")
    private val BARE_AT_HOUR_REGEX = Regex(
        """\b(?:at|@)\s*([01]?\d|2[0-3])\b(?![:\d]|\s*(?:am|pm|min(?:ute)?s?|hrs?|hours?|days?|weeks?|st|nd|rd|th)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val RELATIVE_DAY_REGEX = Regex(
        """\b(today|tonight|tomorrow|yesterday|this morning|this afternoon|this evening|day after tomorrow)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val DISPLAY_DATE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d · HH:mm")
    private val DISPLAY_DATE_TIME_YEAR_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy · HH:mm")
    private val DISPLAY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val DISPLAY_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d")
    private val DISPLAY_DATE_YEAR_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy")

    fun parse(
        hint: String?,
        referenceEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): ParsedDateTimeRange? {
        val raw = hint?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val lower = raw.lowercase()
        val refDateTime = Instant.ofEpochMilli(referenceEpochMs).atZone(zoneId).toLocalDateTime()
        val refDate = refDateTime.toLocalDate()

        // 0. ISO-8601 date+time (e.g. "2026-12-29T15:00:00Z", "2026-12-29 15:00-17:30")
        ISO_DATE_TIME_REGEX.find(raw)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            val sep = m.groupValues[4]
            val h = m.groupValues[5].toIntOrNull()
            val min = m.groupValues[6].toIntOrNull()
            val secStr = m.groupValues[7]
            val rawTz = m.groupValues[8]
            if (y != null && mo != null && d != null && h != null && min != null) {
                val date = runCatching { LocalDate.of(y, mo, d) }.getOrNull()
                if (date != null) {
                    val sec = secStr.toIntOrNull() ?: 0
                    // A "-HH:MM" suffix without seconds or 'T' separator (e.g. "15:00-17:30" or "09:00-11:30")
                    // is a time range, NOT a negative UTC offset.
                    val treatRawTzAsRange = rawTz.startsWith("-") && rawTz.contains(":") &&
                        (secStr.isEmpty() || !sep.equals("T", ignoreCase = true))
                    val effectiveTz = if (rawTz.isNotEmpty() && !treatRawTzAsRange) rawTz else ""
                    val trailingStartIndex = if (treatRawTzAsRange) {
                        m.groups[8]?.range?.first ?: (m.range.last + 1)
                    } else {
                        m.range.last + 1
                    }
                    val trailingText = raw.substring(trailingStartIndex)

                    val resolvedLocalStart = if (effectiveTz.isNotEmpty()) {
                        val normalizedOffset = normalizeIsoOffset(effectiveTz)
                        runCatching {
                            OffsetDateTime.of(date, LocalTime.of(h, min, sec), ZoneOffset.of(normalizedOffset))
                                .toInstant()
                                .atZone(zoneId)
                                .toLocalDateTime()
                        }.getOrElse { LocalDateTime.of(date, LocalTime.of(h, min, sec)) }
                    } else {
                        LocalDateTime.of(date, LocalTime.of(h, min, sec))
                    }

                    val trailingTimes = extractTimes(trailingText, lower)
                    val times = if (trailingTimes.isNotEmpty()) {
                        listOf(resolvedLocalStart.toLocalTime(), trailingTimes.first())
                    } else {
                        listOf(resolvedLocalStart.toLocalTime())
                    }
                    return buildRange(resolvedLocalStart.toLocalDate(), times, lower, zoneId)
                }
            }
        }

        // 1. Relative offsets ("in 2 hours", "in 30 minutes", "in 3 days")
        IN_DURATION_REGEX.find(lower)?.let { m ->
            val amount = m.groupValues[1].toLongOrNull() ?: return@let
            val unit = m.groupValues[2]
            val targetStart = when {
                unit.startsWith("min") -> refDateTime.plusMinutes(amount)
                unit.startsWith("h") -> refDateTime.plusHours(amount)
                unit.startsWith("d") -> refDateTime.plusDays(amount)
                unit.startsWith("w") -> refDateTime.plusWeeks(amount)
                else -> return@let
            }
            if (unit.startsWith("d") || unit.startsWith("w")) {
                val explicitTimes = extractTimes(raw, lower)
                return buildRange(targetStart.toLocalDate(), explicitTimes, lower, zoneId)
            }
            val startMs = targetStart.atZone(zoneId).toInstant().toEpochMilli()
            return ParsedDateTimeRange(
                beginTimeMs = startMs,
                endTimeMs = startMs + DEFAULT_DURATION_MS,
                isAllDay = false,
            )
        }

        // 2. Extract date component if present
        val parsedDate = parseDate(raw, lower, refDate)

        // 3. Extract explicit clock times (start, optional end)
        val times = extractTimes(raw, lower)

        // 4. Infer named time-of-day if no explicit clock time
        val inferredTime = if (times.isEmpty()) inferNamedTime(lower) else null

        if (parsedDate == null && times.isEmpty() && inferredTime == null) {
            return null
        }

        val resolvedDate = parsedDate ?: run {
            val firstTime = times.firstOrNull() ?: inferredTime!!
            // If only a time was mentioned and it already passed today, bump to tomorrow
            if (LocalDateTime.of(refDate, firstTime).isBefore(refDateTime.minusMinutes(5))) {
                refDate.plusDays(1)
            } else {
                refDate
            }
        }

        val effectiveTimes = if (times.isNotEmpty()) times else listOfNotNull(inferredTime)
        return buildRange(resolvedDate, effectiveTimes, lower, zoneId)
    }

    private fun buildRange(
        date: LocalDate,
        times: List<LocalTime>,
        lower: String,
        zoneId: ZoneId,
    ): ParsedDateTimeRange {
        if (times.isEmpty()) {
            // Standard Android CalendarContract all-day event uses UTC midnight boundaries
            val startUtc = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            val endUtc = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            return ParsedDateTimeRange(
                beginTimeMs = startUtc,
                endTimeMs = endUtc,
                isAllDay = true,
            )
        }

        val startTime = times.first()
        val startDateTime = LocalDateTime.of(date, startTime)
        val startMs = startDateTime.atZone(zoneId).toInstant().toEpochMilli()

        val endMs = if (times.size >= 2) {
            val second = times[1]
            val endDt = if (second.isAfter(startTime)) {
                LocalDateTime.of(date, second)
            } else {
                LocalDateTime.of(date.plusDays(1), second)
            }
            endDt.atZone(zoneId).toInstant().toEpochMilli()
        } else {
            val durationMs = if (lower.contains("30 min")) 30L * 60_000L else DEFAULT_DURATION_MS
            startMs + durationMs
        }

        return ParsedDateTimeRange(
            beginTimeMs = startMs,
            endTimeMs = endMs,
            isAllDay = false,
            hasExplicitEndTime = times.size >= 2,
        )
    }

    private fun parseDate(raw: String, lower: String, refDate: LocalDate): LocalDate? {
        // ISO YYYY-MM-DD
        ISO_DATE_REGEX.find(raw)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null) {
                runCatching { LocalDate.of(y, mo, d) }.getOrNull()?.let { return it }
            }
        }

        // Month Day [Year] (e.g. "Dec 28", "January 5, 2027")
        MONTH_DAY_REGEX.find(raw)?.let { m ->
            val month = parseMonth(m.groupValues[1]) ?: return@let
            val day = m.groupValues[2].toIntOrNull() ?: return@let
            val explicitYear = m.groupValues[3].toIntOrNull()
            resolveMonthDay(month, day, explicitYear, refDate)?.let { return it }
        }

        // Day Month [Year] (e.g. "28 Dec", "5th January")
        DAY_MONTH_REGEX.find(raw)?.let { m ->
            val day = m.groupValues[1].toIntOrNull() ?: return@let
            val month = parseMonth(m.groupValues[2]) ?: return@let
            val explicitYear = m.groupValues[3].toIntOrNull()
            resolveMonthDay(month, day, explicitYear, refDate)?.let { return it }
        }

        // Relative keywords
        if (lower.contains("day after tomorrow")) return refDate.plusDays(2)
        if (lower.contains("tomorrow")) return refDate.plusDays(1)
        if (lower.contains("yesterday")) return refDate.minusDays(1)
        if (lower.contains("today") || lower.contains("tonight") ||
            lower.contains("this morning") || lower.contains("this afternoon") || lower.contains("this evening")
        ) {
            return refDate
        }
        if (lower.contains("next week")) {
            val dow = detectWeekday(lower)
            if (dow != null) {
                val nextWeekMonday = refDate.with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                return nextWeekMonday.with(TemporalAdjusters.nextOrSame(dow))
            }
            return refDate.plusWeeks(1)
        }

        // Weekday names ("next Friday", "Mon", "Saturday")
        detectWeekday(lower)?.let { dow ->
            val forceNext = lower.contains("next ")
            val candidate = if (forceNext) {
                refDate.with(TemporalAdjusters.next(dow))
            } else {
                refDate.with(TemporalAdjusters.nextOrSame(dow))
            }
            return candidate
        }

        // Slash dates DD/MM or MM/DD
        SLASH_DATE_REGEX.find(raw)?.let { m ->
            val a = m.groupValues[1].toIntOrNull() ?: return@let
            val b = m.groupValues[2].toIntOrNull() ?: return@let
            val yearRaw = m.groupValues[3].toIntOrNull()
            val explicitYear = yearRaw?.let { if (it < 100) 2000 + it else it }
            val (monthVal, dayVal) = when {
                a > 12 && b in 1..12 -> b to a
                b > 12 && a in 1..12 -> a to b
                else -> b to a // UK default (DD/MM) since user locale is UK/Find X9 Pro
            }
            val month = runCatching { Month.of(monthVal) }.getOrNull() ?: return@let
            resolveMonthDay(month, dayVal, explicitYear, refDate)?.let { return it }
        }

        return null
    }

    private fun resolveMonthDay(
        month: Month,
        day: Int,
        explicitYear: Int?,
        refDate: LocalDate,
    ): LocalDate? {
        if (explicitYear != null) {
            return runCatching { LocalDate.of(explicitYear, month, day) }.getOrNull()
        }
        val thisYear = runCatching { LocalDate.of(refDate.year, month, day) }.getOrNull() ?: return null
        return if (thisYear.isBefore(refDate.minusDays(7))) {
            runCatching { LocalDate.of(refDate.year + 1, month, day) }.getOrDefault(thisYear)
        } else {
            thisYear
        }
    }

    private fun normalizeIsoOffset(tz: String): String {
        val upper = tz.uppercase()
        if (upper == "Z") return "Z"
        // Convert ±HHMM -> ±HH:MM for ZoneOffset.of
        if ((upper.startsWith("+") || upper.startsWith("-")) && upper.length == 5 && !upper.contains(":")) {
            return "${upper.substring(0, 3)}:${upper.substring(3, 5)}"
        }
        return upper
    }

    private fun extractTimes(raw: String, lower: String): List<LocalTime> {
        val matches = ArrayList<Pair<Int, LocalTime>>()

        // 12-hour times with am/pm (take precedence over 24h for overlapping spans)
        val coveredRanges = ArrayList<IntRange>()
        for (m in TIME_12H_REGEX.findAll(raw)) {
            val h12 = m.groupValues[1].toIntOrNull() ?: continue
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3].lowercase()
            val h24 = when {
                ampm == "am" && h12 == 12 -> 0
                ampm == "pm" && h12 != 12 -> h12 + 12
                else -> h12
            }
            if (h24 in 0..23 && min in 0..59) {
                matches.add(m.range.first to LocalTime.of(h24, min))
                coveredRanges.add(m.range)
            }
        }

        // 24-hour HH:mm times not already matched by 12h regex
        for (m in TIME_24H_REGEX.findAll(raw)) {
            if (coveredRanges.any { m.range.first in it || m.range.last in it }) continue
            val h = m.groupValues[1].toIntOrNull() ?: continue
            val min = m.groupValues[2].toIntOrNull() ?: continue
            if (h in 0..23 && min in 0..59) {
                matches.add(m.range.first to LocalTime.of(h, min))
                coveredRanges.add(m.range)
            }
        }

        // Bare "at 8" / "@ 3" hours (e.g. "tonight at 8", "tomorrow at 3") when no explicit clock time matched
        if (matches.isEmpty()) {
            val isEveningContext = lower.contains("tonight") || lower.contains("evening") ||
                lower.contains("afternoon") || lower.contains("dinner") || lower.contains("night")
            val isMorningContext = lower.contains("morning") || lower.contains("breakfast")
            for (m in BARE_AT_HOUR_REGEX.findAll(raw)) {
                val h = m.groupValues[1].toIntOrNull() ?: continue
                val h24 = when {
                    h in 1..11 && isEveningContext -> h + 12
                    h in 1..11 && isMorningContext -> h
                    h in 1..7 -> h + 12 // "at 3" / "at 6" without morning cue defaults to afternoon/evening
                    h in 0..23 -> h
                    else -> continue
                }
                matches.add(m.range.first to LocalTime.of(h24, 0))
            }
        }

        return matches.sortedBy { it.first }.map { it.second }
    }

    private fun inferNamedTime(lower: String): LocalTime? = when {
        Regex("""\bnoon\b|\bmidday\b""").containsMatchIn(lower) -> LocalTime.of(12, 0)
        Regex("""\bmidnight\b""").containsMatchIn(lower) -> LocalTime.of(0, 0)
        lower.contains("tonight") -> LocalTime.of(19, 0)
        lower.contains("evening") -> LocalTime.of(18, 0)
        lower.contains("afternoon") -> LocalTime.of(14, 0)
        lower.contains("morning") -> LocalTime.of(9, 0)
        else -> null
    }

    private fun parseMonth(token: String): Month? = when (token.lowercase().take(3)) {
        "jan" -> Month.JANUARY
        "feb" -> Month.FEBRUARY
        "mar" -> Month.MARCH
        "apr" -> Month.APRIL
        "may" -> Month.MAY
        "jun" -> Month.JUNE
        "jul" -> Month.JULY
        "aug" -> Month.AUGUST
        "sep" -> Month.SEPTEMBER
        "oct" -> Month.OCTOBER
        "nov" -> Month.NOVEMBER
        "dec" -> Month.DECEMBER
        else -> null
    }

    private fun detectWeekday(lower: String): DayOfWeek? {
        val entries = listOf(
            Regex("""\bmon(?:day)?\b""") to DayOfWeek.MONDAY,
            Regex("""\btue(?:s(?:day)?)?\b""") to DayOfWeek.TUESDAY,
            Regex("""\bwed(?:nesday)?\b""") to DayOfWeek.WEDNESDAY,
            Regex("""\bthu(?:r(?:s(?:day)?)?)?\b""") to DayOfWeek.THURSDAY,
            Regex("""\bfri(?:day)?\b""") to DayOfWeek.FRIDAY,
            Regex("""\bsat(?:urday)?\b""") to DayOfWeek.SATURDAY,
            Regex("""\bsun(?:day)?\b""") to DayOfWeek.SUNDAY,
        )
        return entries.firstOrNull { (regex, _) -> regex.containsMatchIn(lower) }?.second
    }

    /**
     * Returns true when [hint] (resolved relative to [referenceEpochMs]) represents a date/time
     * that has already passed relative to [nowMs].
     */
    fun isPast(
        hint: String?,
        referenceEpochMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        val parsed = parse(hint, referenceEpochMs, zoneId) ?: return false
        return if (parsed.isAllDay) {
            val eventDate = Instant.ofEpochMilli(parsed.beginTimeMs).atZone(ZoneOffset.UTC).toLocalDate()
            val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
            eventDate.isBefore(today)
        } else {
            parsed.endTimeMs < nowMs
        }
    }

    /**
     * Formats raw ISO timestamps (e.g. `2026-12-29T15:00:00`) or stale relative hints from earlier
     * days (e.g. `"tomorrow at 3pm"` captured 3 days ago) into a clear, human-readable label like
     * `"Tue, Dec 29 · 15:00"`.
     */
    fun formatDisplayHint(
        hint: String?,
        referenceEpochMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String? {
        val raw = hint?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val isIso = ISO_DATE_TIME_REGEX.containsMatchIn(raw) || ISO_DATE_REGEX.matches(raw)
        val refDate = Instant.ofEpochMilli(referenceEpochMs).atZone(zoneId).toLocalDate()
        val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        val isStaleRelative = RELATIVE_DAY_REGEX.containsMatchIn(raw) && refDate != today

        if (!isIso && !isStaleRelative) return raw

        val parsed = parse(raw, referenceEpochMs, zoneId) ?: return raw
        return if (parsed.isAllDay) {
            val date = Instant.ofEpochMilli(parsed.beginTimeMs).atZone(ZoneOffset.UTC).toLocalDate()
            val fmt = if (date.year == today.year) DISPLAY_DATE_FORMAT else DISPLAY_DATE_YEAR_FORMAT
            fmt.format(date)
        } else {
            val dt = Instant.ofEpochMilli(parsed.beginTimeMs).atZone(zoneId).toLocalDateTime()
            val fmt = if (dt.year == today.year) DISPLAY_DATE_TIME_FORMAT else DISPLAY_DATE_TIME_YEAR_FORMAT
            val startStr = fmt.format(dt)
            if (parsed.hasExplicitEndTime) {
                val endDt = Instant.ofEpochMilli(parsed.endTimeMs).atZone(zoneId).toLocalDateTime()
                "$startStr–${DISPLAY_TIME_FORMAT.format(endDt)}"
            } else {
                startStr
            }
        }
    }

    private const val DEFAULT_DURATION_MS = 60L * 60_000L
}
