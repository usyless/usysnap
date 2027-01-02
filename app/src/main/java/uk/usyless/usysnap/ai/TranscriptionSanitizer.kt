package uk.usyless.usysnap.ai

/**
 * Pure-Kotlin safeguard against ASR repetition loops and gibberish spirals that can occur
 * when neural audio encoders encounter noisy or heavily muffled audio.
 */
object TranscriptionSanitizer {

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val CHAR_RUN_REGEX = Regex("(.)\\1{11,}")
    private val STRIP_PUNCT_REGEX = Regex("[^\\p{L}\\p{N}']+")

    /**
     * Detects degenerate ASR hallucination loops:
     * - 12+ identical consecutive characters (e.g. `"aaaaaaaaaaaa"`)
     * - Single word repeated >= 5 times consecutively
     * - Multi-word n-gram (2..8 words) repeated >= 4 times consecutively
     * - Very low vocabulary diversity on long chunks (>= 24 words with < 22% unique words)
     */
    fun hasDegenerateRepetition(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (CHAR_RUN_REGEX.containsMatchIn(trimmed)) return true

        val tokens = tokenizeNormalized(trimmed)
        if (tokens.size < 5) return false

        // 1. Single-word consecutive run >= 5
        var runLen = 1
        for (i in 1 until tokens.size) {
            if (tokens[i] == tokens[i - 1]) {
                runLen++
                if (runLen >= 5) return true
            } else {
                runLen = 1
            }
        }

        // 2. Multi-word n-gram (2..8) repeated >= 4 consecutive times
        for (n in 2..8) {
            if (tokens.size < n * 4) continue
            var i = 0
            while (i + n * 4 <= tokens.size) {
                var repeats = 1
                var next = i + n
                while (next + n <= tokens.size && sliceEquals(tokens, i, next, n)) {
                    repeats++
                    if (repeats >= 4) return true
                    next += n
                }
                i++
            }
        }

        // 3. Long output with collapsed lexical diversity
        if (tokens.size >= 24) {
            val uniqueRatio = tokens.toSet().size.toFloat() / tokens.size.toFloat()
            if (uniqueRatio < 0.22f) return true
        }
        return false
    }

    /**
     * Collapses runaway consecutive n-gram repetition loops (>= 4 identical consecutive phrases,
     * or >= 5 identical consecutive single words) down to a single clean occurrence while
     * preserving normal natural speech.
     */
    fun collapseRepetitionLoops(text: String): String {
        val rawWords = text.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (rawWords.size < 5) return text.trim()

        var words = rawWords
        var changed = true
        var passes = 0
        while (changed && passes < 4) {
            changed = false
            passes++
            val norm = words.map { normalizeToken(it) }
            val out = ArrayList<String>(words.size)
            var i = 0
            while (i < words.size) {
                var matchedN = 0
                var matchedRepeats = 0
                val maxN = minOf(8, (words.size - i) / 4)
                // Check single-word run >= 5 first, then multi-word 2..8 run >= 4
                if (i + 5 <= words.size && norm[i].isNotEmpty()) {
                    var rep = 1
                    while (i + rep < words.size && norm[i + rep] == norm[i]) rep++
                    if (rep >= 5) {
                        matchedN = 1
                        matchedRepeats = rep
                    }
                }
                if (matchedN == 0) {
                    for (n in 2..maxN) {
                        var rep = 1
                        var next = i + n
                        while (next + n <= words.size && sliceEquals(norm, i, next, n)) {
                            rep++
                            next += n
                        }
                        if (rep >= 4) {
                            matchedN = n
                            matchedRepeats = rep
                            break
                        }
                    }
                }
                if (matchedN > 0) {
                    for (k in 0 until matchedN) out.add(words[i + k])
                    i += matchedN * matchedRepeats
                    changed = true
                } else {
                    out.add(words[i])
                    i++
                }
            }
            words = out
        }
        return words.joinToString(" ").trim()
    }

    private fun tokenizeNormalized(text: String): List<String> =
        text.split(WHITESPACE_REGEX)
            .map { normalizeToken(it) }
            .filter { it.isNotEmpty() }

    private fun normalizeToken(raw: String): String =
        raw.lowercase().replace(STRIP_PUNCT_REGEX, "")

    private fun sliceEquals(list: List<String>, aStart: Int, bStart: Int, length: Int): Boolean {
        for (k in 0 until length) {
            if (list[aStart + k] != list[bStart + k]) return false
        }
        return true
    }
}
