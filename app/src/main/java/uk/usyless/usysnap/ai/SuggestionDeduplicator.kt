package uk.usyless.usysnap.ai

import uk.usyless.usysnap.data.TimelineSuggestion

/**
 * Deterministic deduplication & suppression guard for Mind Space Insights.
 *
 * Ensures that insights the user has already hidden (`dismissed = 1`) do not reappear on
 * subsequent Insights runs even if Gemma 4 slightly rephrases them, while still allowing
 * genuinely distinct new insights from the same capture.
 */
object SuggestionDeduplicator {

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "from", "this", "that", "your", "about", "into",
        "have", "been", "will", "are", "was", "were", "has", "had", "not", "but",
        "you", "can", "all", "any", "its", "our", "out", "per", "via", "use",
        "to", "of", "in", "on", "at", "by", "or", "an", "as", "is", "it", "be",
        "do", "my", "up", "so", "if",
    )

    fun filterFreshSuggestions(
        candidates: List<TimelineSuggestion>,
        existing: List<TimelineSuggestion>,
        maxResults: Int = Int.MAX_VALUE,
    ): List<TimelineSuggestion> {
        val kept = ArrayList<TimelineSuggestion>(candidates.size)
        for (candidate in candidates) {
            if (kept.size >= maxResults) break
            if (isDuplicateOfAny(candidate, existing)) continue
            if (isDuplicateOfAny(candidate, kept)) continue
            kept.add(candidate)
        }
        return kept
    }

    fun isDuplicateOfAny(
        candidate: TimelineSuggestion,
        existing: List<TimelineSuggestion>,
    ): Boolean = existing.any { isDuplicate(candidate, it) }

    fun isDuplicate(
        a: TimelineSuggestion,
        b: TimelineSuggestion,
    ): Boolean {
        val normTitleA = normalizeExact(a.title)
        val normTitleB = normalizeExact(b.title)
        if (normTitleA.isNotEmpty() && normTitleA == normTitleB) return true

        val sharesSource = a.sourceItemIds.isNotEmpty() &&
            b.sourceItemIds.isNotEmpty() &&
            a.sourceItemIds.any { it in b.sourceItemIds }

        val titleTokensA = tokenize(a.title)
        val titleTokensB = tokenize(b.title)
        if (titleTokensA.isNotEmpty() && titleTokensB.isNotEmpty()) {
            val inter = titleTokensA.count { it in titleTokensB }
            val minSize = minOf(titleTokensA.size, titleTokensB.size)
            val unionSize = titleTokensA.size + titleTokensB.size - inter
            val jaccard = inter.toDouble() / unionSize.coerceAtLeast(1).toDouble()
            val containment = inter.toDouble() / minSize.coerceAtLeast(1).toDouble()
            if (sharesSource) {
                if (inter >= 2 && (jaccard >= 0.55 || containment >= 0.75)) {
                    return true
                }
            } else {
                // Across distinct captures, require tighter title similarity so similarly structured
                // items (e.g. two different appointments or project tasks) are not collapsed together.
                if (inter >= 2 && jaccard >= 0.70) {
                    return true
                }
            }
        }

        if (sharesSource) {
            val bodyTokensA = tokenize("${a.title} ${a.detail}")
            val bodyTokensB = tokenize("${b.title} ${b.detail}")
            if (bodyTokensA.isNotEmpty() && bodyTokensB.isNotEmpty()) {
                val inter = bodyTokensA.count { it in bodyTokensB }
                val minSize = minOf(bodyTokensA.size, bodyTokensB.size)
                val unionSize = bodyTokensA.size + bodyTokensB.size - inter
                val jaccard = inter.toDouble() / unionSize.coerceAtLeast(1).toDouble()
                val containment = inter.toDouble() / minSize.coerceAtLeast(1).toDouble()
                if (a.category == b.category) {
                    if (inter >= 2 && (containment >= 0.45 || jaccard >= 0.30)) return true
                } else {
                    if (inter >= 3 && (containment >= 0.55 || jaccard >= 0.40)) return true
                }
            }
        }

        return false
    }

    private fun normalizeExact(text: String): String =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    private fun tokenize(text: String): Set<String> =
        text.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()
}
