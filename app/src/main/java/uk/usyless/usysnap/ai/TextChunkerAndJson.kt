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
 * handling markdown fences and stray prefix/suffix text gracefully.
 */
object LlmJsonExtractor {
    fun extractObject(raw: String): String? = extractBalanced(raw, '{', '}')
    fun extractArray(raw: String): String? = extractBalanced(raw, '[', ']')

    private fun extractBalanced(raw: String, open: Char, close: Char): String? {
        val stripped = raw
            .replace(Regex("```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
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
