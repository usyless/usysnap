package uk.usyless.usysnap.audio

import uk.usyless.usysnap.data.AudioEncodingOption
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class ParsedWavInfo(
    val formatTag: Int,
    val channels: Int,
    val sampleRateHz: Int,
    val bitsPerSample: Int,
    val dataOffset: Long,
    val dataSizeBytes: Long,
) {
    val bytesPerFrame: Int
        get() = channels * (bitsPerSample / 8)

    val durationMs: Long
        get() {
            val frameRate = sampleRateHz.toLong() * bytesPerFrame.toLong()
            if (frameRate <= 0L) return 0L
            return (dataSizeBytes * 1000L) / frameRate
        }
}

/**
 * Writes standard RIFF/WAVE headers for:
 * - Linear PCM (16-bit and 24-bit packed, format tag 1, 44-byte header)
 * - IEEE Float (32-bit float, format tag 3, 58-byte header with cbSize=0 and fact chunk)
 */
object WavHeaderWriter {

    private const val PCM_HEADER_SIZE = 44
    private const val FLOAT_HEADER_SIZE = 58

    fun headerSizeFor(encoding: AudioEncodingOption): Int =
        if (encoding == AudioEncodingOption.PCM_FLOAT_32) FLOAT_HEADER_SIZE else PCM_HEADER_SIZE

    fun buildHeader(
        sampleRateHz: Int,
        channels: Int,
        encoding: AudioEncodingOption,
        dataSizeBytes: Long,
    ): ByteArray {
        val headerSize = headerSizeFor(encoding)
        val clampedDataSize = dataSizeBytes.coerceIn(0L, 0x7FFF_FF00L).toInt()
        val riffChunkSize = (headerSize - 8) + clampedDataSize
        val bytesPerSample = encoding.bitsPerSample / 8
        val blockAlign = (channels * bytesPerSample).toShort()
        val byteRate = sampleRateHz * channels * bytesPerSample

        val buf = ByteBuffer.allocate(headerSize).order(ByteOrder.LITTLE_ENDIAN)
        // RIFF header
        buf.put('R'.code.toByte())
        buf.put('I'.code.toByte())
        buf.put('F'.code.toByte())
        buf.put('F'.code.toByte())
        buf.putInt(riffChunkSize)
        buf.put('W'.code.toByte())
        buf.put('A'.code.toByte())
        buf.put('V'.code.toByte())
        buf.put('E'.code.toByte())

        // fmt chunk
        buf.put('f'.code.toByte())
        buf.put('m'.code.toByte())
        buf.put('t'.code.toByte())
        buf.put(' '.code.toByte())

        val isFloat = encoding == AudioEncodingOption.PCM_FLOAT_32
        buf.putInt(if (isFloat) 18 else 16) // fmt chunk size
        buf.putShort(encoding.wavFormatTag)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRateHz)
        buf.putInt(byteRate)
        buf.putShort(blockAlign)
        buf.putShort(encoding.bitsPerSample.toShort())

        if (isFloat) {
            buf.putShort(0) // cbSize = 0
            // fact chunk (required by WAVE spec for non-PCM formats like IEEE Float)
            val sampleFrames = if (blockAlign > 0) clampedDataSize / blockAlign else 0
            buf.put('f'.code.toByte())
            buf.put('a'.code.toByte())
            buf.put('c'.code.toByte())
            buf.put('t'.code.toByte())
            buf.putInt(4)
            buf.putInt(sampleFrames)
        }

        // data chunk
        buf.put('d'.code.toByte())
        buf.put('a'.code.toByte())
        buf.put('t'.code.toByte())
        buf.put('a'.code.toByte())
        buf.putInt(clampedDataSize)

        return buf.array()
    }

    fun writePlaceholderHeader(
        out: OutputStream,
        sampleRateHz: Int,
        channels: Int,
        encoding: AudioEncodingOption,
    ) {
        out.write(buildHeader(sampleRateHz, channels, encoding, 0L))
    }

    fun finalizeHeader(
        file: File,
        sampleRateHz: Int,
        channels: Int,
        encoding: AudioEncodingOption,
        dataSizeBytes: Long,
    ) {
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0L)
            raf.write(buildHeader(sampleRateHz, channels, encoding, dataSizeBytes))
        }
    }

    fun parseHeader(file: File): ParsedWavInfo? {
        if (!file.exists() || file.length() < PCM_HEADER_SIZE) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val riff = ByteArray(12)
                raf.readFully(riff)
                if (String(riff, 0, 4) != "RIFF" || String(riff, 8, 4) != "WAVE") return null

                var formatTag = 0
                var channels = 0
                var sampleRate = 0
                var bitsPerSample = 0
                var dataOffset = -1L
                var dataSize = -1L

                val chunkHeader = ByteArray(8)
                while (raf.filePointer + 8 <= raf.length()) {
                    raf.readFully(chunkHeader)
                    val id = String(chunkHeader, 0, 4)
                    val size = ByteBuffer.wrap(chunkHeader, 4, 4)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .int
                        .toLong() and 0xFFFF_FFFFL

                    if (id == "fmt " && size >= 16) {
                        val fmt = ByteArray(16)
                        raf.readFully(fmt)
                        val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        formatTag = bb.short.toInt() and 0xFFFF
                        channels = bb.short.toInt() and 0xFFFF
                        sampleRate = bb.int
                        bb.int // byteRate
                        bb.short // blockAlign
                        bitsPerSample = bb.short.toInt() and 0xFFFF
                        val extra = size - 16
                        if (extra > 0) raf.seek(raf.filePointer + extra)
                    } else if (id == "data") {
                        dataOffset = raf.filePointer
                        dataSize = minOf(size, raf.length() - dataOffset)
                        break
                    } else {
                        val padded = size + (size and 1L)
                        raf.seek(raf.filePointer + padded)
                    }
                }

                if (formatTag == 0 || channels == 0 || sampleRate == 0 || bitsPerSample == 0 || dataOffset < 0) {
                    null
                } else {
                    ParsedWavInfo(
                        formatTag = formatTag,
                        channels = channels,
                        sampleRateHz = sampleRate,
                        bitsPerSample = bitsPerSample,
                        dataOffset = dataOffset,
                        dataSizeBytes = dataSize,
                    )
                }
            }
        }.getOrNull()
    }
}
