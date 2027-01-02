package uk.usyless.usysnap.ai

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.math.exp

/**
 * Splits long text into overlapping chunks suitable for EmbeddingGemma 2 indexing.
 */
object TextChunker {
    fun chunk(
        text: String,
        maxChars: Int = 950,
        overlapChars: Int = 140,
    ): List<String> {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return emptyList()
        if (cleaned.length <= maxChars) return listOf(cleaned)

        val chunks = ArrayList<String>()
        var start = 0
        val stepMin = (maxChars - overlapChars).coerceAtLeast(100)
        while (start < cleaned.length) {
            val hardEnd = (start + maxChars).coerceAtMost(cleaned.length)
            var cut = hardEnd
            if (hardEnd < cleaned.length) {
                val searchFloor = (start + stepMin / 2).coerceAtLeast(start + 1)
                val sentenceBreak = cleaned.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'), hardEnd - 1)
                val spaceBreak = cleaned.lastIndexOf(' ', hardEnd - 1)
                cut = when {
                    sentenceBreak >= searchFloor -> sentenceBreak + 1
                    spaceBreak >= searchFloor -> spaceBreak
                    else -> hardEnd
                }
            }
            val piece = cleaned.substring(start, cut).trim()
            if (piece.isNotEmpty()) {
                chunks.add(piece)
            }
            if (cut >= cleaned.length) break
            start = (cut - overlapChars).coerceAtLeast(start + 1)
        }
        return chunks
    }
}

/**
 * Extracts the first top-level JSON object `{...}` or array `[...]` from an LLM response,
 * handling markdown fences, stray prefix/suffix text, and mid-response token truncation.
 */
object LlmJsonExtractor {
    private val JSON_NUMBER_REGEX = Regex("^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$")
    private val INCOMPLETE_UNICODE_ESCAPE_REGEX = Regex("\\\\u[0-9a-fA-F]{0,3}$")

    fun extractObject(raw: String): String? = extractBalanced(raw, '{', '}')
    fun extractArray(raw: String): String? = extractBalanced(raw, '[', ']')

    /**
     * Best-effort repair for a JSON object that was cut off mid-generation (e.g. hitting
     * `maxOutputToken` or `maxNumTokens`). Closes any unclosed string, strips an incomplete
     * trailing key/colon/comma/primitive, and closes open `[` / `{` containers.
     *
     * Returns `null` if no JSON object start exists or nothing beyond `{}` can be recovered.
     */
    fun salvageTruncatedObject(raw: String): String? {
        extractObject(raw)?.let { return it }

        val stripped = stripMarkdownFences(raw)
        val start = stripped.indexOf('{')
        if (start < 0) return null

        val out = StringBuilder(stripped.length - start + 16)
        val stack = ArrayDeque<Char>()
        var inString = false
        var escaped = false

        for (i in start until stripped.length) {
            val ch = stripped[i]
            out.append(ch)
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{', '[' -> stack.addLast(ch)
                    '}' -> {
                        if (stack.lastOrNull() == '{') {
                            stack.removeLast()
                            if (stack.isEmpty()) return out.toString()
                        } else {
                            return null
                        }
                    }
                    ']' -> {
                        if (stack.lastOrNull() == '[') {
                            stack.removeLast()
                        } else {
                            return null
                        }
                    }
                }
            }
        }

        if (stack.isEmpty()) return null

        if (inString) {
            trimIncompleteStringTail(out)
            out.append('"')
        }

        var firstContainer = true
        while (stack.isNotEmpty()) {
            val container = stack.removeLast()
            if (firstContainer) {
                trimIncompleteContainerTail(out, container)
                firstContainer = false
            }
            out.append(if (container == '{') '}' else ']')
        }

        val repaired = out.toString().trim()
        return if (repaired == "{}") null else repaired
    }

    private fun stripMarkdownFences(raw: String): String = raw
        .replace(Regex("```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
        .replace("```", "")
        .trim()

    private fun extractBalanced(raw: String, open: Char, close: Char): String? {
        val stripped = stripMarkdownFences(raw)
        val start = stripped.indexOf(open)
        if (start < 0) return null

        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until stripped.length) {
            val ch = stripped[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    open -> depth += 1
                    close -> {
                        depth -= 1
                        if (depth == 0) {
                            return stripped.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    private fun countPrecedingBackslashes(sb: StringBuilder, indexExclusive: Int): Int {
        var count = 0
        var i = indexExclusive - 1
        while (i >= 0 && sb[i] == '\\') {
            count++
            i--
        }
        return count
    }

    private fun trimIncompleteStringTail(out: StringBuilder) {
        val unicodeMatch = INCOMPLETE_UNICODE_ESCAPE_REGEX.find(out)
        if (unicodeMatch != null && countPrecedingBackslashes(out, unicodeMatch.range.first) % 2 == 0) {
            out.setLength(unicodeMatch.range.first)
        }
        if (countPrecedingBackslashes(out, out.length) % 2 == 1) {
            out.setLength(out.length - 1)
        }
    }

    private fun trimTrailingWhitespace(sb: StringBuilder) {
        while (sb.isNotEmpty() && sb[sb.length - 1].isWhitespace()) {
            sb.setLength(sb.length - 1)
        }
    }

    private fun findOpeningQuote(sb: StringBuilder, closingQuoteIdx: Int): Int {
        var i = closingQuoteIdx - 1
        while (i >= 0) {
            if (sb[i] == '"' && countPrecedingBackslashes(sb, i) % 2 == 0) {
                return i
            }
            i--
        }
        return -1
    }

    private fun trimTrailingComma(sb: StringBuilder) {
        trimTrailingWhitespace(sb)
        if (sb.isNotEmpty() && sb[sb.length - 1] == ',') {
            sb.setLength(sb.length - 1)
            trimTrailingWhitespace(sb)
        }
    }

    private fun dropPrecedingKeyAndColon(sb: StringBuilder) {
        trimTrailingWhitespace(sb)
        if (sb.isEmpty() || sb[sb.length - 1] != ':') return
        sb.setLength(sb.length - 1) // drop ':'
        trimTrailingWhitespace(sb)
        if (sb.isNotEmpty() && sb[sb.length - 1] == '"') {
            val openIdx = findOpeningQuote(sb, sb.length - 1)
            if (openIdx >= 0) {
                sb.setLength(openIdx)
                trimTrailingComma(sb)
            }
        }
    }

    private fun isCompleteJsonPrimitive(token: String): Boolean =
        token == "true" || token == "false" || token == "null" || JSON_NUMBER_REGEX.matches(token)

    private fun trimIncompleteContainerTail(out: StringBuilder, container: Char) {
        trimTrailingWhitespace(out)
        if (out.isEmpty()) return
        val last = out[out.length - 1]
        if (last == container) return
        if (last == ',') {
            out.setLength(out.length - 1)
            trimTrailingWhitespace(out)
            return
        }

        if (container == '{') {
            when (last) {
                '}', ']' -> return
                ':' -> {
                    dropPrecedingKeyAndColon(out)
                    return
                }
                '"' -> {
                    val openIdx = findOpeningQuote(out, out.length - 1)
                    if (openIdx < 0) return
                    var prev = openIdx - 1
                    while (prev >= 0 && out[prev].isWhitespace()) prev--
                    // If not preceded by ':', this string is an incomplete object key with no value.
                    if (prev < 0 || out[prev] != ':') {
                        out.setLength(openIdx)
                        trimTrailingComma(out)
                    }
                    return
                }
                else -> {
                    var tokenStart = out.length
                    while (tokenStart > 0) {
                        val c = out[tokenStart - 1]
                        if (c.isWhitespace() || c == ':' || c == ',' || c == '{') break
                        tokenStart--
                    }
                    val token = out.substring(tokenStart)
                    var prev = tokenStart - 1
                    while (prev >= 0 && out[prev].isWhitespace()) prev--
                    val afterColon = prev >= 0 && out[prev] == ':'
                    if (afterColon && isCompleteJsonPrimitive(token)) {
                        return
                    }
                    out.setLength(tokenStart)
                    if (afterColon) {
                        dropPrecedingKeyAndColon(out)
                    } else {
                        trimTrailingComma(out)
                    }
                }
            }
        } else {
            // Inside an array '['
            if (last == '"' || last == '}' || last == ']') return
            var tokenStart = out.length
            while (tokenStart > 0) {
                val c = out[tokenStart - 1]
                if (c.isWhitespace() || c == ',' || c == '[') break
                tokenStart--
            }
            val token = out.substring(tokenStart)
            if (isCompleteJsonPrimitive(token)) return
            out.setLength(tokenStart)
            trimTrailingComma(out)
        }
    }
}

enum class SearchModePreference(val label: String) {
    TEXT_ONLY("Text"),
    AUTO("Auto"),
    SEARCH_ONLY("Semantic"),
    ASK_LLM("Ask Gemma"),
    STANDALONE_CHAT("Standalone"),
}

enum class ResolvedSearchMode {
    DIRECT_RESULTS,
    LLM_ANSWER,
    STANDALONE_CHAT,
}

/**
 * Decides whether a user's search bar input is a direct lookup (fast vector + FTS results)
 * or a natural-language question / synthesis request that should invoke Gemma 4 E4B.
 */
object SearchIntentRouter {

    private val QUESTION_PREFIXES = setOf(
        "what", "whats", "what's", "when", "whens", "when's", "where", "wheres", "where's",
        "who", "whos", "who's", "why", "how", "did", "do", "does", "have", "has", "had",
        "can", "could", "should", "would", "is", "are", "was", "were", "will", "which",
        "summarize", "summarise", "recap", "explain", "tell", "list", "show", "remind",
        "any", "anything", "compare", "plan", "outline", "check",
    )

    private val SYNTHESIS_PHRASES = listOf(
        "what did i", "did i say", "did i mention", "need to do", "to do", "todo",
        "upcoming", "my ideas", "my plans", "action items", "where is", "what time",
        "how much", "summarize", "summarise", "remind me", "tell me about",
    )

    fun route(
        query: String,
        preference: SearchModePreference = SearchModePreference.AUTO,
    ): ResolvedSearchMode {
        return when (preference) {
            SearchModePreference.TEXT_ONLY,
            SearchModePreference.SEARCH_ONLY -> ResolvedSearchMode.DIRECT_RESULTS
            SearchModePreference.ASK_LLM -> ResolvedSearchMode.LLM_ANSWER
            SearchModePreference.STANDALONE_CHAT -> ResolvedSearchMode.STANDALONE_CHAT
            SearchModePreference.AUTO -> autoRoute(query)
        }
    }

    private fun autoRoute(query: String): ResolvedSearchMode {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return ResolvedSearchMode.DIRECT_RESULTS
        if (trimmed.endsWith("?")) return ResolvedSearchMode.LLM_ANSWER

        val lower = trimmed.lowercase()
        if (SYNTHESIS_PHRASES.any { lower.contains(it) }) {
            return ResolvedSearchMode.LLM_ANSWER
        }

        val words = lower.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return ResolvedSearchMode.DIRECT_RESULTS

        if (words.first() in QUESTION_PREFIXES && words.size >= 2) {
            return ResolvedSearchMode.LLM_ANSWER
        }

        // Long conversational sentences benefit from structured synthesis
        if (words.size >= 6) {
            return ResolvedSearchMode.LLM_ANSWER
        }

        return ResolvedSearchMode.DIRECT_RESULTS
    }
}

data class TemporalQueryHint(
    val windowStartMs: Long? = null,
    val windowEndMs: Long? = null,
    val prefersRecent: Boolean = false,
    val prefersUpcoming: Boolean = false,
    val label: String? = null,
) {
    val hasWindow: Boolean
        get() = windowStartMs != null || windowEndMs != null
}

/**
 * Extracts time intent from search queries and computes time-aware relevance multipliers
 * so recency, date windows, and upcoming events all influence ranking.
 */
object TemporalQueryAnalyzer {

    private const val DAY_MS = 86_400_000L

    private val UPCOMING_REGEX = Regex(
        "\\b(?:upcoming|tomorrow|next\\s+week|later|due|schedule|scheduled|appointment|appointments|event|events)\\b",
    )
    private val RECENT_REGEX = Regex(
        "\\b(?:recent|recently|latest|last|just\\s+said|newest)\\b",
    )
    private val TODAY_REGEX = Regex("\\b(?:today|this\\s+morning|tonight|earlier\\s+today)\\b")
    private val YESTERDAY_REGEX = Regex("\\byesterday\\b")
    private val THIS_WEEK_REGEX = Regex("\\bthis\\s+week\\b")
    private val LAST_WEEK_REGEX = Regex("\\blast\\s+week\\b")
    private val PAST_FEW_DAYS_REGEX = Regex("\\b(?:past\\s+few\\s+days|last\\s+few\\s+days|couple\\s+days)\\b")
    private val THIS_MONTH_REGEX = Regex("\\bthis\\s+month\\b")
    private val LAST_MONTH_REGEX = Regex("\\blast\\s+month\\b")

    private val WEEKDAY_ENTRIES = listOf(
        "monday" to DayOfWeek.MONDAY,
        "tuesday" to DayOfWeek.TUESDAY,
        "wednesday" to DayOfWeek.WEDNESDAY,
        "thursday" to DayOfWeek.THURSDAY,
        "friday" to DayOfWeek.FRIDAY,
        "saturday" to DayOfWeek.SATURDAY,
        "sunday" to DayOfWeek.SUNDAY,
    )

    fun analyze(
        query: String,
        nowEpochMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): TemporalQueryHint {
        val lower = query.lowercase()
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()

        fun startOfDay(date: LocalDate): Long = date.atStartOfDay(zoneId).toInstant().toEpochMilli()
        fun endOfDay(date: LocalDate): Long = date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli() - 1L

        val prefersUpcoming = UPCOMING_REGEX.containsMatchIn(lower)

        return when {
            TODAY_REGEX.containsMatchIn(lower) ->
                TemporalQueryHint(
                    windowStartMs = startOfDay(today),
                    windowEndMs = endOfDay(today),
                    prefersRecent = true,
                    prefersUpcoming = prefersUpcoming,
                    label = "Today",
                )

            YESTERDAY_REGEX.containsMatchIn(lower) ->
                TemporalQueryHint(
                    windowStartMs = startOfDay(today.minusDays(1)),
                    windowEndMs = endOfDay(today.minusDays(1)),
                    prefersRecent = false,
                    prefersUpcoming = prefersUpcoming,
                    label = "Yesterday",
                )

            THIS_WEEK_REGEX.containsMatchIn(lower) ->
                TemporalQueryHint(
                    windowStartMs = startOfDay(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))),
                    windowEndMs = endOfDay(today),
                    prefersRecent = true,
                    prefersUpcoming = prefersUpcoming,
                    label = "This week",
                )

            LAST_WEEK_REGEX.containsMatchIn(lower) -> {
                val thisMon = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                val prevMon = thisMon.minusWeeks(1)
                TemporalQueryHint(
                    windowStartMs = startOfDay(prevMon),
                    windowEndMs = endOfDay(thisMon.minusDays(1)),
                    prefersRecent = false,
                    prefersUpcoming = prefersUpcoming,
                    label = "Last week",
                )
            }

            PAST_FEW_DAYS_REGEX.containsMatchIn(lower) ->
                TemporalQueryHint(
                    windowStartMs = startOfDay(today.minusDays(4)),
                    windowEndMs = endOfDay(today),
                    prefersRecent = true,
                    prefersUpcoming = prefersUpcoming,
                    label = "Past few days",
                )

            THIS_MONTH_REGEX.containsMatchIn(lower) ->
                TemporalQueryHint(
                    windowStartMs = startOfDay(today.withDayOfMonth(1)),
                    windowEndMs = endOfDay(today),
                    prefersRecent = true,
                    prefersUpcoming = prefersUpcoming,
                    label = "This month",
                )

            LAST_MONTH_REGEX.containsMatchIn(lower) -> {
                val firstPrev = today.minusMonths(1).withDayOfMonth(1)
                val lastPrev = today.withDayOfMonth(1).minusDays(1)
                TemporalQueryHint(
                    windowStartMs = startOfDay(firstPrev),
                    windowEndMs = endOfDay(lastPrev),
                    prefersRecent = false,
                    prefersUpcoming = prefersUpcoming,
                    label = "Last month",
                )
            }

            else -> {
                val weekdayMatch = detectWeekday(lower)
                if (weekdayMatch != null) {
                    val (name, weekday) = weekdayMatch
                    val displayName = name.replaceFirstChar { it.uppercase() }
                    val isFutureWeekday = Regex("\\b(?:next|coming|this\\s+coming|upcoming)\\s+$name\\b")
                        .containsMatchIn(lower)
                    val isExplicitLastWeekday = Regex("\\blast\\s+$name\\b").containsMatchIn(lower)
                    if (isFutureWeekday) {
                        // Asking about a future weekday (e.g. "next Friday"): never restrict capture
                        // timestamps to last Friday; boost notes carrying upcoming dates/times instead.
                        TemporalQueryHint(
                            windowStartMs = null,
                            windowEndMs = null,
                            prefersRecent = false,
                            prefersUpcoming = true,
                            label = "Upcoming $displayName",
                        )
                    } else {
                        val target = if (isExplicitLastWeekday) {
                            today.with(TemporalAdjusters.previous(weekday))
                        } else {
                            today.with(TemporalAdjusters.previousOrSame(weekday))
                        }
                        TemporalQueryHint(
                            windowStartMs = startOfDay(target),
                            windowEndMs = endOfDay(target),
                            prefersRecent = false,
                            prefersUpcoming = prefersUpcoming,
                            label = displayName,
                        )
                    }
                } else {
                    val prefersRecent = RECENT_REGEX.containsMatchIn(lower)
                    TemporalQueryHint(
                        prefersRecent = prefersRecent,
                        prefersUpcoming = prefersUpcoming,
                        label = if (prefersRecent) "Recent" else if (prefersUpcoming) "Upcoming" else null,
                    )
                }
            }
        }
    }

    /**
     * Returns a multiplicative time relevance weight for a timeline item.
     * - Items inside an explicit query date window get a strong boost (1.45x).
     * - Items outside an explicit window decay smoothly based on distance in days.
     * - Even without an explicit window, newer items get a gentle recency prior so time always matters.
     */
    fun computeTemporalWeight(
        itemEpochMs: Long,
        nowEpochMs: Long,
        hint: TemporalQueryHint,
        hasDateOrTimeSignals: Boolean,
    ): Float {
        val ageDays = ((nowEpochMs - itemEpochMs).coerceAtLeast(0L)).toDouble() / DAY_MS.toDouble()
        var weight = 1.0

        if (hint.hasWindow) {
            val start = hint.windowStartMs ?: Long.MIN_VALUE
            val end = hint.windowEndMs ?: Long.MAX_VALUE
            weight = when {
                itemEpochMs in start..end -> 1.48
                itemEpochMs < start -> {
                    val distDays = (start - itemEpochMs).toDouble() / DAY_MS.toDouble()
                    (0.55 + 0.40 * exp(-distDays / 3.0))
                }
                else -> {
                    val distDays = (itemEpochMs - end).toDouble() / DAY_MS.toDouble()
                    (0.65 + 0.35 * exp(-distDays / 3.0))
                }
            }
        } else if (hint.prefersRecent) {
            // Steep recency boost for "recent / latest / just said"
            weight = 0.85 + 0.45 * exp(-ageDays / 5.0)
        } else {
            // Default gentle time-awareness: recent items get up to +14% tie-breaking advantage
            weight = 0.96 + 0.14 * exp(-ageDays / 21.0)
        }

        if (hint.prefersUpcoming && hasDateOrTimeSignals) {
            weight *= 1.18
        }

        return weight.toFloat()
    }

    private fun detectWeekday(lower: String): Pair<String, DayOfWeek>? {
        return WEEKDAY_ENTRIES.firstOrNull { (name, _) ->
            Regex("\\b$name\\b").containsMatchIn(lower)
        }
    }
}
