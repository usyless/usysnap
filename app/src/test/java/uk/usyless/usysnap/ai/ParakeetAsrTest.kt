package uk.usyless.usysnap.ai

import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.ModelType
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class ParakeetAsrTest {

    @Test
    fun melSpectrogramProducesExpectedShapeAndNormalization() {
        val empty = ParakeetMelSpectrogram.compute(FloatArray(0))
        assertEquals(ParakeetMelSpectrogram.N_MELS * ParakeetMelSpectrogram.N_FRAMES, empty.size)
        assertTrue(empty.all { it == 0f })

        // 1 second of 440 Hz + 1320 Hz tone -> 100 valid frames out of 500
        val sampleRate = ParakeetMelSpectrogram.SAMPLE_RATE_HZ
        val audio = FloatArray(sampleRate) { i ->
            (0.4 * sin(2.0 * PI * 440.0 * i / sampleRate) +
                0.2 * sin(2.0 * PI * 1320.0 * i / sampleRate)).toFloat()
        }
        val mel = ParakeetMelSpectrogram.compute(audio, audio.size)
        assertEquals(128 * 500, mel.size)
        assertTrue("All mel features must be finite", mel.all { it.isFinite() })
        assertTrue("Mel features must contain non-zero signal", mel.any { it != 0f })

        // Valid frames (0..99) have ~0 mean per mel band; padded frames (100..499) are exactly 0
        for (m in 0 until ParakeetMelSpectrogram.N_MELS) {
            val rowOffset = m * ParakeetMelSpectrogram.N_FRAMES
            var sum = 0.0
            for (f in 0 until 100) {
                sum += mel[rowOffset + f].toDouble()
            }
            assertTrue("Mel band $m mean should be near 0 (was ${sum / 100.0})", abs(sum / 100.0) < 1e-4)
            for (f in 100 until 500) {
                assertEquals("Padded frame $f in band $m must be 0", 0f, mel[rowOffset + f], 0f)
            }
        }
    }

    @Test
    fun bundledParakeetVocabAssetLoadsAndDecodesMetaspaceTokens() {
        val assetFile = File("src/main/assets/${ParakeetTokenizer.ASSET_PATH}").takeIf { it.isFile }
            ?: File("app/src/main/assets/${ParakeetTokenizer.ASSET_PATH}")
        assertTrue("Missing ${ParakeetTokenizer.ASSET_PATH} at ${assetFile.absolutePath}", assetFile.isFile)

        val lines = assetFile.readLines(Charsets.UTF_8)
        assertEquals(ParakeetTokenizer.BLANK_TOKEN_ID, lines.size)

        val tokenizer = ParakeetTokenizer.fromLines(lines)
        assertEquals(8192, tokenizer.vocabSize)

        // Find real subwords in the bundled vocab and test decoding + skipping special/blank tokens
        val theIdx = lines.indexOf("\u2581The")
        val goodIdx = lines.indexOf("\u2581good")
        val timeIdx = lines.indexOf("\u2581time")
        val periodIdx = lines.indexOf(".")
        assertTrue(
            "Expected Metaspace tokens in vocab",
            theIdx >= ParakeetTokenizer.FIRST_TEXT_TOKEN_ID &&
                goodIdx >= ParakeetTokenizer.FIRST_TEXT_TOKEN_ID &&
                timeIdx >= ParakeetTokenizer.FIRST_TEXT_TOKEN_ID &&
                periodIdx >= ParakeetTokenizer.FIRST_TEXT_TOKEN_ID,
        )

        val decoded = tokenizer.decode(
            intArrayOf(
                0, // <unk>
                4, // <|startoftranscript|>
                theIdx,
                goodIdx,
                timeIdx,
                periodIdx,
                ParakeetTokenizer.BLANK_TOKEN_ID, // <blank>
            ),
        )
        assertEquals("The good time.", decoded)
    }

    @Test
    fun tokenMergerStitchesOverlappingWindowsWithoutDuplicatingWords() {
        val vocab = mapOf(
            1 to "The",
            2 to "quick",
            3 to "brown",
            4 to "fox",
            5 to "jumps",
            6 to "over",
            7 to "the",
            8 to "lazy",
            9 to "dog.",
        )
        val merger = ParakeetTokenMerger(
            decodeTokens = { ids -> ids.map { vocab[it] }.filterNotNull().joinToString(" ") },
            overlapRatio = 0.4f,
        )

        // Window 1 (0..5s, maxTime=63): "The quick brown fox jumps"
        merger.acceptWindow(
            listOf(
                1 to 5,
                2 to 15,
                3 to 28,
                4 to 42,
                5 to 55,
            ),
            endTimestamp = 63,
        )

        // Window 2 (3..8s, shifted by 37 frames): overlaps "fox jumps" and continues "over the lazy dog."
        merger.acceptWindow(
            listOf(
                4 to 5,
                5 to 18,
                6 to 30,
                7 to 40,
                8 to 50,
                9 to 60,
            ),
            endTimestamp = 63,
        )

        assertEquals("The quick brown fox jumps over the lazy dog.", merger.finish())
    }

    @Test
    fun downloadCatalogEnforcesVisionEmbeddingAndMt6993Parakeet() {
        // EmbeddingGemma 2 must NOT offer the text-only 270M download anymore
        assertTrue(
            ModelStorageManager.EMBEDDING_DOWNLOAD_LINKS.none {
                it.url.contains("text-270m", ignoreCase = true) ||
                    it.title.contains("270M", ignoreCase = true)
            },
        )
        assertTrue(ModelStorageManager.EMBEDDING_DOWNLOAD_LINKS.any { it.url.contains("740m", ignoreCase = true) })

        // Parakeet TDT MT6993 NPU model is the primary recommended link
        val primaryParakeet = ModelStorageManager.PARAKEET_DOWNLOAD_LINKS.first()
        assertEquals(
            "https://huggingface.co/timmyboy26/parakeet-tdt-0.6b-v3-LiteRT-NPU/resolve/main/parakeet_tdt_0.6b_v3_5s_f32_stateful_MediaTek_MT6993.tflite?download=true",
            primaryParakeet.url,
        )
        assertTrue(ModelStorageManager.prefersNpuBackend(primaryParakeet.url))

        // InspectedModelPayload preserves Parakeet ASR metadata across JSON cache round-trip
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val parakeetInfo = InspectedModelInfo(
            file = File("/data/user/0/uk.usyless.usysnap/files/models/parakeet_asr__MT6993.tflite"),
            displayName = "parakeet_tdt_0.6b_v3_5s_f32_stateful_MediaTek_MT6993.tflite",
            fileSizeBytes = 1_260_000_000L,
            signature = "deadbeef1234",
            modelType = ModelType.UNKNOWN,
            supportsText = false,
            supportsVision = false,
            supportsAudio = true,
            embeddingDimension = null,
            textBackends = listOf(BackendType.NPU, BackendType.CPU),
            isParakeetAsr = true,
            detailSummary = "5s Stateful TDT · 25 Languages",
        )
        val roundTripped = json.decodeFromString<InspectedModelPayload>(
            json.encodeToString(InspectedModelPayload.from(parakeetInfo)),
        ).toDomain()
        assertEquals(parakeetInfo, roundTripped)
        assertNotNull(roundTripped.detailSummary)
        assertEquals("5s Stateful TDT · 25 Languages", roundTripped.modalitiesSummary)
    }
}
