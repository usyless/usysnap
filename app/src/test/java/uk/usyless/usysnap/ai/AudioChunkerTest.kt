package uk.usyless.usysnap.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
    fun officialGemma4PromptMatchesGuidelines() {
        val prompt = GemmaSessionRunner.officialTranscriptionPrompt("English")
        assertTrue(prompt.contains("Transcribe the following speech segment in English into English text."))
        assertTrue(prompt.contains("Only output the transcription, with no newlines."))
        assertTrue(prompt.contains("write 1.7 and not one point seven"))
    }
}
