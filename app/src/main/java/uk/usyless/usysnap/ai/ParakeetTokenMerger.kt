package uk.usyless.usysnap.ai

import kotlin.math.ceil

/**
 * Timestamp-aligned + Levenshtein overlapping-window token merger for Parakeet TDT 5-second
 * sliding windows (2 s overlap / 3 s step, `overlapRatio = 0.4f`).
 *
 * Adapted from Google's `google-ai-edge/litert-samples` `LevenshteinTokenMerger` for offline
 * batch transcription with deterministic end-of-audio flushing.
 */
class ParakeetTokenMerger(
    private val decodeTokens: (IntArray) -> String,
    private val overlapRatio: Float = DEFAULT_OVERLAP_RATIO,
    private val searchWindow: Int = 2,
    private val maxLevenshteinDistance: Int = 5,
    private val pivotFactor: Float = 0.6f,
) {
    private val confirmedSegments = ArrayList<String>()
    private var lastUnconfirmedText: String = ""

    private var prevWords = listOf<String>()
    private var prevWordTimestamps = listOf<Int>()
    private var prevWordIndexOfUnconfirmed = -1
    private var prevWordIndexOfPivot = -1
    private val currentTokens = ArrayList<Int>()
    private val currentWordTimestamps = ArrayList<Int>()
    private var lastConfirmedWords = listOf<String>()

    /**
     * Feeds a single decoded window's `(tokenId, timeIndex)` pairs followed by [endTimestamp]
     * (i.e. `maxTimeIndex`, typically `63` for Parakeet 5 s windows).
     */
    fun acceptWindow(tokensWithTimestamps: List<Pair<Int, Int>>, endTimestamp: Int) {
        for ((tokenId, timestamp) in tokensWithTimestamps) {
            processStep(tokenId, timestamp)
        }
        processStep(END_OF_SEQUENCE, endTimestamp)
    }

    /**
     * Returns the full stitched transcript after all windows have been accepted.
     */
    fun finish(): String {
        val parts = ArrayList<String>(confirmedSegments.size + 1)
        confirmedSegments.forEach { seg ->
            if (seg.isNotBlank()) parts.add(seg.trim())
        }
        if (lastUnconfirmedText.isNotBlank()) {
            parts.add(lastUnconfirmedText.trim())
        }
        return parts.joinToString(" ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    private fun processStep(tokenId: Int, timestamp: Int) {
        val isEndOfSequence = tokenId == END_OF_SEQUENCE
        if (!isEndOfSequence) {
            currentTokens.add(tokenId)
        }

        val currentWords = detokenize(currentTokens.toIntArray())
        if (timestamp != NO_TIMESTAMP) {
            while (currentWords.size > currentWordTimestamps.size) {
                currentWordTimestamps.add(timestamp)
            }
        }

        val emitted = if (isEndOfSequence) {
            val out = getConfirmedAndUnconfirmedAtEndOfSequence(currentWords)
            if (timestamp != NO_TIMESTAMP) {
                val timestampStep = (timestamp * (1f - overlapRatio)).toInt()
                prevWordTimestamps = prevWordTimestamps.map { it - timestampStep }
            }
            currentTokens.clear()
            currentWordTimestamps.clear()
            prevWordIndexOfUnconfirmed = -1
            prevWordIndexOfPivot = -1
            out
        } else if (prevWords.isEmpty()) {
            DecodedChunk("", currentWords.joinToString(" "))
        } else if (
            (timestamp != NO_TIMESTAMP && prevWordTimestamps.isNotEmpty() && timestamp < prevWordTimestamps.last()) ||
            (timestamp == NO_TIMESTAMP && currentWords.size < prevWords.size * overlapRatio)
        ) {
            null
        } else if (prevWordIndexOfUnconfirmed != -1) {
            DecodedChunk("", mergeIntoUnconfirmedText(currentWords).joinToString(" "))
        } else {
            alignAndSplitPrevAndCurrent(currentWords)
        }

        if (emitted != null) {
            if (emitted.confirmedText.isNotBlank()) {
                confirmedSegments.add(emitted.confirmedText)
            }
            lastUnconfirmedText = emitted.unconfirmedText
        }
    }

    private data class DecodedChunk(
        val confirmedText: String,
        val unconfirmedText: String,
    )

    private fun getConfirmedAndUnconfirmedAtEndOfSequence(currentWords: List<String>): DecodedChunk? {
        val mergedWords = mergeIntoUnconfirmedText(currentWords)
        val mergedTimestamps = mergeTimestamps(mergedWords.size)
        if (mergedWords.isEmpty() && prevWords.isNotEmpty()) {
            lastConfirmedWords = prevWords
            prevWords = mergedWords
            prevWordTimestamps = mergedTimestamps
            return DecodedChunk(lastConfirmedWords.joinToString(" "), "")
        }

        prevWords = dedupWords(lastConfirmedWords, mergedWords, mergedWords.size)
        prevWordTimestamps =
            mergedTimestamps.drop((mergedTimestamps.size - prevWords.size).coerceAtLeast(0))
        if (prevWords.isNotEmpty() && prevWordIndexOfUnconfirmed == -1) {
            return DecodedChunk("", prevWords.joinToString(" "))
        }
        return null
    }

    private fun alignAndSplitPrevAndCurrent(currentWords: List<String>): DecodedChunk {
        val middleIndexToSearch =
            if (prevWordTimestamps.isNotEmpty() && currentWordTimestamps.isNotEmpty()) {
                val targetTimestamp = currentWordTimestamps.first()
                prevWordTimestamps
                    .indexOfFirst { it >= targetTimestamp }
                    .let { idx -> if (idx != -1) idx else (prevWords.size * (1f - overlapRatio)).toInt() }
            } else {
                (prevWords.size * (1f - overlapRatio)).toInt()
            }

        var minDistance = maxLevenshteinDistance
        prevWordIndexOfUnconfirmed = (middleIndexToSearch + searchWindow + 1).coerceAtMost(prevWords.size)
        if (prevWords.isNotEmpty()) {
            for (i in -searchWindow..searchWindow) {
                val startIndex = (middleIndexToSearch + i).coerceIn(prevWords.indices)
                val endIndex = (startIndex + currentWords.size).coerceAtMost(prevWords.size)
                val dist = levenshtein(
                    canonicalize(prevWords.subList(startIndex, endIndex)),
                    canonicalize(
                        currentWords.subList(0, (endIndex - startIndex).coerceAtMost(currentWords.size)),
                    ),
                )
                if (dist < minDistance) {
                    minDistance = dist
                    prevWordIndexOfUnconfirmed = startIndex
                }
            }
        }
        val unconfirmedUntilPivot = ceil((prevWords.size - prevWordIndexOfUnconfirmed) * pivotFactor).toInt()
        prevWordIndexOfPivot = (prevWordIndexOfUnconfirmed + unconfirmedUntilPivot).coerceAtMost(prevWords.size)
        lastConfirmedWords = prevWords.subList(0, prevWordIndexOfUnconfirmed)
        return DecodedChunk(
            lastConfirmedWords.joinToString(" "),
            mergeIntoUnconfirmedText(currentWords).joinToString(" "),
        )
    }

    private fun detokenize(tokens: IntArray): List<String> =
        decodeTokens(tokens).split(' ').map { it.trim() }.filter { it.isNotEmpty() }

    private fun mergeIntoUnconfirmedText(currentWords: List<String>): List<String> =
        if (prevWordIndexOfUnconfirmed == -1) {
            currentWords
        } else {
            mergeIntoUnconfirmedText(
                prevWords = prevWords,
                prevWordTimestamps = prevWordTimestamps,
                currentWords = currentWords,
                currentWordTimestamps = currentWordTimestamps,
                overlapRatio = overlapRatio,
                pivotFactor = pivotFactor,
                prevWordIndexOfUnconfirmed = prevWordIndexOfUnconfirmed,
                prevWordIndexOfPivot = prevWordIndexOfPivot,
            )
        }

    private fun mergeTimestamps(numMergedWords: Int): List<Int> {
        if (numMergedWords == 0) return emptyList()
        if (prevWordTimestamps.isEmpty() ||
            prevWordIndexOfUnconfirmed == -1 ||
            prevWordIndexOfUnconfirmed == prevWordIndexOfPivot
        ) {
            return currentWordTimestamps.toList()
        }
        val numWordsFromPrev = prevWordIndexOfPivot - prevWordIndexOfUnconfirmed
        val timestampsFromPrev = prevWordTimestamps.subList(prevWordIndexOfUnconfirmed, prevWordIndexOfPivot)
        val numWordsFromCurrent = (numMergedWords - numWordsFromPrev).coerceAtLeast(0)
        val timestampsFromCurrent = currentWordTimestamps.drop(
            (currentWordTimestamps.size - numWordsFromCurrent).coerceAtLeast(0),
        )
        return timestampsFromPrev + timestampsFromCurrent
    }

    companion object {
        const val END_OF_SEQUENCE = -1
        const val NO_TIMESTAMP = -1
        const val DEFAULT_OVERLAP_RATIO = 0.4f // 2s overlap on 5s window
        private val PUNCT_REGEX = Regex("[\\p{Punct}]")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        internal fun levenshtein(s1: String, s2: String): Int {
            val dp = Array(s1.length + 1) { IntArray(s2.length + 1) }
            for (i in 0..s1.length) dp[i][0] = i
            for (j in 0..s2.length) dp[0][j] = j
            for (i in 1..s1.length) {
                for (j in 1..s2.length) {
                    val deletion = dp[i - 1][j] + 1
                    val insertion = dp[i][j - 1] + 1
                    val substitution = dp[i - 1][j - 1] + if (s1[i - 1] == s2[j - 1]) 0 else 1
                    dp[i][j] = minOf(deletion, insertion, substitution)
                }
            }
            return dp[s1.length][s2.length]
        }

        internal fun mergeIntoUnconfirmedText(
            prevWords: List<String>,
            prevWordTimestamps: List<Int>,
            currentWords: List<String>,
            currentWordTimestamps: List<Int>,
            overlapRatio: Float,
            pivotFactor: Float,
            prevWordIndexOfUnconfirmed: Int,
            prevWordIndexOfPivot: Int,
        ): List<String> {
            val useTimestamps = currentWordTimestamps.isNotEmpty() && prevWordTimestamps.isNotEmpty()
            val numWordsBeforePivotInCurrent = if (useTimestamps) {
                val timestampAtPivot = if (prevWordIndexOfPivot >= prevWordTimestamps.size) {
                    prevWordTimestamps.last() + 1
                } else {
                    prevWordTimestamps[prevWordIndexOfPivot]
                }
                currentWordTimestamps.count { it < timestampAtPivot }
            } else {
                val numWordsOverlapInCurrent =
                    ceil(currentWords.size * overlapRatio)
                        .toInt()
                        .coerceAtLeast(prevWords.size - prevWordIndexOfUnconfirmed)
                (numWordsOverlapInCurrent * pivotFactor).toInt().coerceAtMost(currentWords.size)
            }
            val numWordsAfterPivotInCurrent = currentWords.size - numWordsBeforePivotInCurrent
            if (numWordsAfterPivotInCurrent < prevWords.size - prevWordIndexOfPivot) {
                return prevWords.subList(prevWordIndexOfUnconfirmed, prevWords.size)
            }

            val unconfirmedInPrev = prevWords.subList(prevWordIndexOfUnconfirmed, prevWordIndexOfPivot)
            val unconfirmedInCurrent = currentWords.subList(numWordsBeforePivotInCurrent, currentWords.size)
            return unconfirmedInPrev + dedupWords(unconfirmedInPrev, unconfirmedInCurrent)
        }

        internal fun dedupWords(
            prevWords: List<String>,
            currentWords: List<String>,
            searchWindow: Int = 2,
        ): List<String> {
            val maxSearch = searchWindow.coerceAtMost(minOf(prevWords.size, currentWords.size))
            for (i in maxSearch downTo 1) {
                if (
                    closeEnough(
                        canonicalize(prevWords.subList(prevWords.size - i, prevWords.size)),
                        canonicalize(currentWords.subList(0, i)),
                    )
                ) {
                    return currentWords.subList(i, currentWords.size)
                }
            }
            return currentWords
        }

        internal fun canonicalize(words: List<String>): String =
            words.joinToString(" ") { it.lowercase() }.replace(PUNCT_REGEX, "")

        internal fun closeEnough(s1: String, s2: String): Boolean {
            val minLen = minOf(s1.length, s2.length)
            val prefix1 = s1.substring(0, minLen)
            val prefix2 = s2.substring(0, minLen)
            return if (minLen <= 3) prefix1 == prefix2 else levenshtein(prefix1, prefix2) <= 1
        }
    }
}
