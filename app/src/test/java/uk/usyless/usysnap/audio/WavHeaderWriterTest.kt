package uk.usyless.usysnap.audio

import uk.usyless.usysnap.data.AudioEncodingOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

class WavHeaderWriterTest {

    @Test
    fun writesAndParsesFloat32WavHeader() {
        val temp = File.createTempFile("usysnap_f32_", ".wav")
        try {
            val dataBytes = 48_000L * 4L // 1 second mono float32
            temp.outputStream().use { out ->
                out.write(WavHeaderWriter.buildHeader(48_000, 1, AudioEncodingOption.PCM_FLOAT_32, dataBytes))
                out.write(ByteArray(dataBytes.toInt()))
            }
            val parsed = WavHeaderWriter.parseHeader(temp)
            assertNotNull(parsed)
            assertEquals(3, parsed!!.formatTag)
            assertEquals(1, parsed.channels)
            assertEquals(48_000, parsed.sampleRateHz)
            assertEquals(32, parsed.bitsPerSample)
            assertEquals(58L, parsed.dataOffset)
            assertEquals(dataBytes, parsed.dataSizeBytes)
            assertEquals(1_000L, parsed.durationMs)
        } finally {
            temp.delete()
        }
    }

    @Test
    fun writesAndParsesPcm24StereoWavHeader() {
        val temp = File.createTempFile("usysnap_p24_", ".wav")
        try {
            val dataBytes = 48_000L * 2L * 3L // 1 second stereo 24-bit
            temp.outputStream().use { out ->
                out.write(WavHeaderWriter.buildHeader(48_000, 2, AudioEncodingOption.PCM_24, dataBytes))
                out.write(ByteArray(dataBytes.toInt()))
            }
            val parsed = WavHeaderWriter.parseHeader(temp)
            assertNotNull(parsed)
            assertEquals(1, parsed!!.formatTag)
            assertEquals(2, parsed.channels)
            assertEquals(48_000, parsed.sampleRateHz)
            assertEquals(24, parsed.bitsPerSample)
            assertEquals(44L, parsed.dataOffset)
            assertEquals(dataBytes, parsed.dataSizeBytes)
            assertEquals(1_000L, parsed.durationMs)
        } finally {
            temp.delete()
        }
    }
}
