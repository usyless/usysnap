package uk.usyless.usysnap.ai

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Lightweight pure-Kotlin Metaspace BPE detokenizer for NVIDIA `parakeet-tdt-0.6b-v3`.
 *
 * Replaces the 36 MB native `libtokenizers_c.a` C++ dependency from the reference sample with a
 * 54 KB bundled vocabulary asset (`assets/parakeet_v3_vocab.txt`). Token IDs `0..273` are control
 * and special tokens (`<unk>`, `<pad>`, `<|...|>`), IDs `274..8191` are SentencePiece Metaspace
 * subwords using `▁` (`\u2581`), and ID `8192` is `<blank>`.
 */
class ParakeetTokenizer(private val vocab: Array<String>) {

    val vocabSize: Int
        get() = vocab.size

    fun decode(tokenIds: IntArray): String {
        if (tokenIds.isEmpty()) return ""
        val sb = StringBuilder(tokenIds.size * 4)
        for (id in tokenIds) {
            if (id < FIRST_TEXT_TOKEN_ID || id >= vocab.size) continue
            val piece = vocab[id]
            if (piece.isEmpty()) continue
            sb.append(piece)
        }
        return sb.toString()
            .replace(METASPACE_CHAR, ' ')
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    companion object {
        const val ASSET_PATH = "parakeet_v3_vocab.txt"
        const val BLANK_TOKEN_ID = 8192
        const val FIRST_TEXT_TOKEN_ID = 274
        private const val METASPACE_CHAR = '\u2581'
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        fun fromAssets(context: Context): ParakeetTokenizer {
            val tokens = context.assets.open(ASSET_PATH).use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readLines()
            }
            require(tokens.size >= BLANK_TOKEN_ID) {
                "Invalid Parakeet vocab asset: expected $BLANK_TOKEN_ID tokens, found ${tokens.size}"
            }
            return ParakeetTokenizer(tokens.toTypedArray())
        }

        fun fromLines(lines: List<String>): ParakeetTokenizer = ParakeetTokenizer(lines.toTypedArray())
    }
}
