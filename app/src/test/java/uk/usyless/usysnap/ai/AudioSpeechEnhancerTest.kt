package uk.usyless.usysnap.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.usyless.usysnap.audio.WavHeaderWriter
import uk.usyless.usysnap.data.AudioEncodingOption
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class AudioSpeechEnhancerTest {

    @Test
    fun antiAliasedDownsamplerRejectsOutOfBandEnergyAndPreservesSpeech() {
        val sr = 48_000
        val len = sr // 1 second
        // 14 kHz tone is well above 8 kHz Nyquist of 16 kHz output (naive linear downsampling aliases it to 2 kHz!)
        val highTone = FloatArray(len) { i -> (0.8 * sin(2.0 * PI * 14_000.0 * i / sr)).toFloat() }
        val inBandTone = FloatArray(len) { i -> (0.8 * sin(2.0 * PI * 1_000.0 * i / sr)).toFloat() }

        val downHigh = AudioChunker.resampleAntiAliasedFloat(highTone, sourceRateHz = sr, targetRateHz = 16_000)
        val downInBand = AudioChunker.resampleAntiAliasedFloat(inBandTone, sourceRateHz = sr, targetRateHz = 16_000)

        // Skip brief startup settling (first 500 samples)
        val rmsHigh = rms(downHigh, 500, downHigh.size)
        val rmsInBand = rms(downInBand, 500, downInBand.size)

        assertTrue("Expected in-band 1 kHz tone preserved (~0.56 RMS), got $rmsInBand", rmsInBand > 0.50f)
        assertTrue("Expected 14 kHz out-of-band tone attenuated > 30 dB (< 0.02 RMS), got $rmsHigh", rmsHigh < 0.02f)
    }

    @Test
    fun quietMuffledRecordingIsBoostedClarifiedAndNeverClipped() {
        val sr = 16_000
        val len = sr * 3 // 3 seconds
        // Simulate a quiet UNPROCESSED muffled voice: strong 300 Hz fundamental/low-mid + weak 3 kHz consonant energy
        // Amplitude ~0.015 (-36 dBFS), plus DC offset and 30 Hz pocket rumble
        val muffled = FloatArray(len) { i ->
            val t = i.toDouble() / sr
            val dcAndRumble = 0.02 + 0.015 * sin(2.0 * PI * 30.0 * t)
            val voice = 0.014 * sin(2.0 * PI * 300.0 * t) +
                0.008 * sin(2.0 * PI * 480.0 * t) +
                0.0009 * sin(2.0 * PI * 3_000.0 * t)
            (dcAndRumble + voice).toFloat()
        }

        val result = AudioSpeechEnhancer.enhance(muffled)
        assertTrue("Enhanced output must not be empty", result.samples.isNotEmpty())
        assertTrue(
            "Expected adaptive presence boost on muffled voice, got ${result.metrics.presenceBoostDb} dB",
            result.metrics.presenceBoostDb >= 3.0f,
        )
        assertTrue(
            "Expected low-mid mud trim on muffled voice, got ${result.metrics.mudTrimDb} dB",
            result.metrics.mudTrimDb >= 1.0f,
        )
        assertTrue(
            "Expected active speech RMS normalized near -18 dBFS (0.09..0.18), got ${result.metrics.outputRms}",
            result.metrics.outputRms in 0.09f..0.18f,
        )

        var maxAbs = 0f
        var sum = 0.0
        for (s in result.samples) {
            assertTrue("Output contains non-finite sample", s.isFinite())
            val a = abs(s)
            if (a > maxAbs) maxAbs = a
            sum += s
        }
        assertTrue("Soft limiter must prevent hard clipping (< 0.99), got $maxAbs", maxAbs < 0.99f)
        val meanAbs = abs(sum / result.samples.size)
        assertTrue("DC offset must be removed (< 0.005), got $meanAbs", meanAbs < 0.005)
    }

    @Test
    fun alreadyClearSpeechStaysTransparentWithoutOverSharpening() {
        val sr = 16_000
        val len = sr * 2
        // Clear balanced speech spectrum: healthy 2.5 kHz / 3.5 kHz consonant presence relative to 300 Hz low-mids
        val clear = FloatArray(len) { i ->
            val t = i.toDouble() / sr
            (0.14 * sin(2.0 * PI * 300.0 * t) +
                0.08 * sin(2.0 * PI * 2_400.0 * t) +
                0.06 * sin(2.0 * PI * 3_600.0 * t)).toFloat()
        }

        val result = AudioSpeechEnhancer.enhance(clear)
        assertEquals("Clear speech should receive 0 dB presence boost", 0f, result.metrics.presenceBoostDb, 0.01f)
        assertEquals("Clear speech should receive 0 dB mud trim", 0f, result.metrics.mudTrimDb, 0.01f)
    }

    @Test
    fun stationaryHumIsGentlyDenoisedWithoutArtifacts() {
        val sr = 16_000
        val len = sr * 4 // 4 seconds: 1s hum, 2s speech+hum, 1s hum
        val signal = FloatArray(len) { i ->
            val t = i.toDouble() / sr
            // Stationary 250 Hz + 500 Hz fan hum at low level
            val hum = 0.008 * sin(2.0 * PI * 250.0 * t) + 0.005 * sin(2.0 * PI * 500.0 * t)
            val speech = if (t in 1.0..3.0) {
                0.08 * sin(2.0 * PI * 350.0 * t) + 0.04 * sin(2.0 * PI * 2_200.0 * t)
            } else {
                0.0
            }
            (hum + speech).toFloat()
        }

        val result = AudioSpeechEnhancer.enhance(signal)
        assertTrue("Expected gentle Wiener denoising to engage on hum + speech", result.metrics.appliedDenoise)
        // Leading/trailing hum-only regions should also be trimmed significantly
        assertTrue(
            "Expected dead-air trimming to shorten 4s clip (< 3.2s), got ${result.samples.size} samples",
            result.samples.size < (3.2 * sr).toInt(),
        )
    }

    @Test
    fun longInternalSilenceGapIsCompactedAndPureSilenceReturnsEmptyChunks() {
        val sr = 16_000
        // 1s speech + 5s silence + 1s speech = 7s total
        val withGap = FloatArray(sr * 7) { i ->
            val t = i.toDouble() / sr
            if (t in 0.2..1.0 || t in 6.0..6.8) {
                (0.15 * sin(2.0 * PI * 600.0 * t)).toFloat()
            } else {
                0f
            }
        }
        val compacted = AudioSpeechEnhancer.enhance(withGap)
        // 0.8s + 0.7s compacted gap + 0.8s + ~0.6s edge pads ~= 2.9s (much shorter than 7s!)
        assertTrue(
            "Expected 5s internal silence gap to compact (< 4.0s), got ${compacted.samples.size / sr.toFloat()}s",
            compacted.samples.size < sr * 4,
        )

        // Pure digital silence WAV file decodes cleanly with hasDecodableAudio=true and 0 chunks
        val tmpSilent = File.createTempFile("silent_wav_", ".wav")
        try {
            val frames = sr * 2
            val dataBytes = frames.toLong() * 2L
            FileOutputStream(tmpSilent).use { out ->
                out.write(WavHeaderWriter.buildHeader(sr, 1, AudioEncodingOption.PCM_16, dataBytes))
                out.write(ByteArray(dataBytes.toInt()))
            }
            val prepared = AudioChunker.decodeAndChunkForTranscription(tmpSilent)
            assertTrue(prepared.hasDecodableAudio)
            assertTrue(prepared.wavChunks.isEmpty())
        } finally {
            tmpSilent.delete()
        }
    }

    @Test
    fun multiChunkSplitSkipsPureSilenceTrailingChunk() {
        val sr = 16_000
        // 28 seconds of active speech followed by 8 seconds of dead silence (36s total -> 2 chunks if unfiltered)
        val samples = ShortArray(36 * sr) { i ->
            if (i < 28 * sr) {
                (8_000.0 * sin(2.0 * PI * 500.0 * i / sr)).toInt().toShort()
            } else {
                0
            }
        }
        val chunks = AudioChunker.splitPcmIntoWavChunks(samples, maxChunkSeconds = 30, skipSilentChunks = true)
        assertEquals("Trailing pure-silence chunk should be skipped", 1, chunks.size)
    }

    @Test
    fun transcriptionSanitizerDetectsAndCollapsesDegenerateLoopsOnly() {
        // Normal speech should never trigger
        assertFalse(TranscriptionSanitizer.hasDegenerateRepetition("Pick up milk and eggs on the way home at 6 pm."))
        assertFalse(TranscriptionSanitizer.hasDegenerateRepetition("That was very very very good coffee."))
        assertFalse(TranscriptionSanitizer.hasDegenerateRepetition("No no no no, let's do Thursday instead."))

        // Single-word loop >= 5
        val wordLoop = "Remind me to call the the the the the the the"
        assertTrue(TranscriptionSanitizer.hasDegenerateRepetition(wordLoop))
        assertEquals("Remind me to call the", TranscriptionSanitizer.collapseRepetitionLoops(wordLoop))

        // Multi-word phrase loop >= 4
        val phraseLoop = "Buy coffee tomorrow I need to go I need to go I need to go I need to go I need to go"
        assertTrue(TranscriptionSanitizer.hasDegenerateRepetition(phraseLoop))
        assertEquals(
            "Buy coffee tomorrow I need to go",
            TranscriptionSanitizer.collapseRepetitionLoops(phraseLoop),
        )

        // Character run
        assertTrue(TranscriptionSanitizer.hasDegenerateRepetition("uhhhhhhhhhhhhhhh"))
    }

    private fun rms(samples: FloatArray, start: Int, end: Int): Float {
        var sumSq = 0.0
        val count = (end - start).coerceAtLeast(1)
        for (i in start until end) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / count).toFloat()
    }
}
