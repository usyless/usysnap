package uk.usyless.usysnap.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.usyless.usysnap.audio.WavHeaderWriter
import uk.usyless.usysnap.data.AudioEncodingOption
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

class AudioChunkerTest {

    @Test
    fun shortRecordingProducesSingleValid16kMonoWav() {
        // 5 seconds of 16 kHz mono audio
        val samples = ShortArray(5 * 16_000) { i -> (i % 1000).toShort() }
        val chunks = AudioChunker.splitPcmIntoWavChunks(samples, maxChunkSeconds = 30)

        assertEquals(1, chunks.size)
        val wav = chunks[0]
        assertEquals(44 + samples.size * 2, wav.size)
        assertEquals('R'.code.toByte(), wav[0])
        assertEquals('I'.code.toByte(), wav[1])
        assertEquals('F'.code.toByte(), wav[2])
        assertEquals('F'.code.toByte(), wav[3])
        assertEquals('W'.code.toByte(), wav[8])
        assertEquals('A'.code.toByte(), wav[9])
        assertEquals('V'.code.toByte(), wav[10])
        assertEquals('E'.code.toByte(), wav[11])

        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1.toShort(), bb.getShort(20)) // Linear PCM
        assertEquals(1.toShort(), bb.getShort(22)) // Mono
        assertEquals(16_000, bb.getInt(24)) // Sample rate
        assertEquals(16.toShort(), bb.getShort(34)) // 16-bit
        assertEquals(samples.size * 2, bb.getInt(40)) // Data bytes
    }

    @Test
    fun longRecordingSplitsNearSilenceWithin30Seconds() {
        val sampleRate = 16_000
        // 65 seconds total, loud tone except silence around 26.5s..27.5s
        val samples = ShortArray(65 * sampleRate) { idx ->
            val sec = idx.toDouble() / sampleRate.toDouble()
            if (sec in 26.5..27.5) 0 else 12_000
        }

        val chunks = AudioChunker.splitPcmIntoWavChunks(samples, maxChunkSeconds = 30)
        assertEquals(3, chunks.size)

        // First chunk should cut right in the silent pause (~26.5s..27.5s)
        val firstChunkSamples = (chunks[0].size - 44) / 2
        val firstChunkSec = firstChunkSamples.toDouble() / sampleRate.toDouble()
        assertTrue("Expected cut in silence window, got $firstChunkSec s", firstChunkSec in 26.4..27.6)

        // Every chunk must be <= 30 seconds
        for (chunk in chunks) {
            val chunkSamples = (chunk.size - 44) / 2
            assertTrue(chunkSamples <= 30 * sampleRate)
            assertTrue(chunkSamples > 0)
        }
    }

    @Test
    fun linearResample48kTo16kReducesLengthByFactorOfThree() {
        val src = FloatArray(48_000) { 0.5f }
        val resampled = AudioChunker.resampleLinear(src, sourceRateHz = 48_000, targetRateHz = 16_000)
        assertEquals(16_000, resampled.size)
        assertTrue(resampled[8_000] > 15_000)
    }

    @Test
    fun streamingResamplerMatchesBatchResampleAcrossSampleRates() {
        val rates = listOf(8_000, 16_000, 44_100, 48_000, 96_000)
        for (rate in rates) {
            val len = rate / 10 + 137 // non-aligned block size
            val src = FloatArray(len) { i ->
                (0.75 * sin(2.0 * Math.PI * 440.0 * i / rate)).toFloat()
            }
            val expected = AudioChunker.resampleLinear(src, sourceRateHz = rate, targetRateHz = 16_000)
            val streaming = AudioChunker.StreamingMonoResampler(
                sourceRateHz = rate,
                targetRateHz = 16_000,
                initialCapacity = 64, // force growth
                antiAlias = false,
            )
            for (s in src) streaming.pushSample(s)
            val actual = streaming.finish()
            assertArrayEquals("Mismatch for sourceRate=$rate", expected, actual)
        }
    }

    @Test
    fun decodeWavStreams96kStereoFloat24BitAnd16BitAcrossMultipleBlocks() {
        // 2 seconds @ 96 kHz stereo 32-bit float = 1,536,000 bytes (> 23 x 64 KB blocks)
        val tmpFloat = File.createTempFile("chunker_96k_f32_", ".wav")
        val tmp24 = File.createTempFile("chunker_48k_p24_", ".wav")
        val tmp16 = File.createTempFile("chunker_44k_p16_", ".wav")
        try {
            val frames96k = 96_000 * 2
            val dataBytes96k = frames96k.toLong() * 2L * 4L
            FileOutputStream(tmpFloat).use { out ->
                out.write(WavHeaderWriter.buildHeader(96_000, 2, AudioEncodingOption.PCM_FLOAT_32, dataBytes96k))
                val bb = ByteBuffer.allocate(8 * 1024).order(ByteOrder.LITTLE_ENDIAN)
                var written = 0
                while (written < frames96k) {
                    bb.clear()
                    val batch = minOf(1024, frames96k - written)
                    for (i in 0 until batch) {
                        // Left = 0.75, Right = 0.25 -> Mono average = 0.50
                        bb.putFloat(0.75f)
                        bb.putFloat(0.25f)
                    }
                    out.write(bb.array(), 0, batch * 8)
                    written += batch
                }
            }
            val chunksFloat = AudioChunker.decodeAndChunkToWav(tmpFloat, enhanceSpeech = false)
            assertEquals(1, chunksFloat.size)
            val outSamplesFloat = (chunksFloat[0].size - 44) / 2
            assertEquals(16_000 * 2, outSamplesFloat)
            val midSampleFloat = ByteBuffer.wrap(chunksFloat[0]).order(ByteOrder.LITTLE_ENDIAN).getShort(44 + 16_000 * 2)
            assertTrue("Expected ~16384 for 0.5f mono average, got $midSampleFloat", midSampleFloat in 16_300..16_450)

            // 2 seconds @ 48 kHz stereo 24-bit PCM = 576,000 bytes (> 8 x 64 KB blocks)
            val frames48k = 48_000 * 2
            val dataBytes48k = frames48k.toLong() * 2L * 3L
            FileOutputStream(tmp24).use { out ->
                out.write(WavHeaderWriter.buildHeader(48_000, 2, AudioEncodingOption.PCM_24, dataBytes48k))
                val sample24 = 4_194_304 // +0.5
                val frame = byteArrayOf(
                    (sample24 and 0xFF).toByte(),
                    ((sample24 shr 8) and 0xFF).toByte(),
                    ((sample24 shr 16) and 0xFF).toByte(),
                    (sample24 and 0xFF).toByte(),
                    ((sample24 shr 8) and 0xFF).toByte(),
                    ((sample24 shr 16) and 0xFF).toByte(),
                )
                val block = ByteArray(frame.size * 1000)
                for (i in 0 until 1000) System.arraycopy(frame, 0, block, i * 6, 6)
                repeat(frames48k / 1000) { out.write(block) }
            }
            val chunks24 = AudioChunker.decodeAndChunkToWav(tmp24, enhanceSpeech = false)
            assertEquals(1, chunks24.size)
            assertEquals(16_000 * 2, (chunks24[0].size - 44) / 2)
            val midSample24 = ByteBuffer.wrap(chunks24[0]).order(ByteOrder.LITTLE_ENDIAN).getShort(44 + 16_000 * 2)
            assertTrue("Expected ~16384 for 24-bit +0.5, got $midSample24", midSample24 in 16_300..16_450)

            // 2 seconds @ 44.1 kHz mono 16-bit PCM = 176,400 bytes (> 2 x 64 KB blocks)
            val frames44k = 44_100 * 2
            val dataBytes44k = frames44k.toLong() * 2L
            FileOutputStream(tmp16).use { out ->
                out.write(WavHeaderWriter.buildHeader(44_100, 1, AudioEncodingOption.PCM_16, dataBytes44k))
                val bb = ByteBuffer.allocate(2 * 1000).order(ByteOrder.LITTLE_ENDIAN)
                repeat(1000) { bb.putShort(-16_384) }
                val fullBlocks = frames44k / 1000
                repeat(fullBlocks) { out.write(bb.array()) }
                val rem = frames44k % 1000
                if (rem > 0) out.write(bb.array(), 0, rem * 2)
            }
            val chunks16 = AudioChunker.decodeAndChunkToWav(tmp16, enhanceSpeech = false)
            assertEquals(1, chunks16.size)
            assertEquals(16_000 * 2, (chunks16[0].size - 44) / 2)
            val midSample16 = ByteBuffer.wrap(chunks16[0]).order(ByteOrder.LITTLE_ENDIAN).getShort(44 + 16_000 * 2)
            assertTrue("Expected ~-16384 for 16-bit -0.5, got $midSample16", midSample16 in -16_450..-16_300)
        } finally {
            tmpFloat.delete()
            tmp24.delete()
            tmp16.delete()
        }
    }

    @Test
    fun officialGemma4PromptMatchesGuidelines() {
        val prompt = GemmaSessionRunner.officialTranscriptionPrompt("English")
        assertTrue(prompt.contains("Transcribe the following speech segment in English into English text."))
        assertTrue(prompt.contains("Only output the transcription, with no newlines."))
        assertTrue(prompt.contains("write 1.7 and not one point seven"))
    }

    @Test
    fun floatToShortAndResamplerHandleNonFiniteSamplesWithoutCrashing() {
        assertEquals(0.toShort(), AudioChunker.floatToShort(Float.NaN))
        assertEquals(32767.toShort(), AudioChunker.floatToShort(Float.POSITIVE_INFINITY))
        assertEquals((-32767).toShort(), AudioChunker.floatToShort(Float.NEGATIVE_INFINITY))

        val withNan = floatArrayOf(0f, Float.NaN, 0.5f, Float.POSITIVE_INFINITY, -0.5f)
        val out = AudioChunker.resampleLinear(withNan, sourceRateHz = 16_000, targetRateHz = 16_000)
        assertEquals(5, out.size)
        assertEquals(0.toShort(), out[1])
    }
}
