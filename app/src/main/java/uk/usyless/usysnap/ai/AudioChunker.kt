package uk.usyless.usysnap.ai

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import uk.usyless.usysnap.audio.WavHeaderWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Decodes any UsySnap recording (32-bit float WAV, 24-bit PCM WAV, 16-bit PCM WAV, or AAC M4A)
 * into 16 kHz mono 16-bit PCM and splits it into <=30-second WAV segments for Gemma 4 E4B ASR.
 *
 * Splits prefer quiet frames in the 24s..30s window so speech is not cut mid-word.
 */
object AudioChunker {

    const val TARGET_SAMPLE_RATE_HZ = 16_000
    const val MAX_CHUNK_SECONDS = 30
    private const val MIN_SPLIT_SEARCH_SECONDS = 24
    private const val WINDOW_MS = 200

    fun decodeAndChunkToWav(file: File, maxChunkSeconds: Int = MAX_CHUNK_SECONDS): List<ByteArray> {
        val mono16k = if (file.name.endsWith(".wav", ignoreCase = true)) {
            decodeWavToMono16k(file)
        } else {
            decodeCompressedToMono16k(file)
        }
        if (mono16k.isEmpty()) return emptyList()
        return splitPcmIntoWavChunks(mono16k, maxChunkSeconds)
    }

    /**
     * Pure Kotlin chunker: splits 16 kHz mono 16-bit PCM into valid RIFF/WAVE byte arrays
     * each at most [maxChunkSeconds] long.
     */
    fun splitPcmIntoWavChunks(
        mono16kSamples: ShortArray,
        maxChunkSeconds: Int = MAX_CHUNK_SECONDS,
    ): List<ByteArray> {
        if (mono16kSamples.isEmpty()) return emptyList()
        val maxSamples = (maxChunkSeconds.coerceAtLeast(5)) * TARGET_SAMPLE_RATE_HZ
        if (mono16kSamples.size <= maxSamples) {
            return listOf(wrapMono16kWav(mono16kSamples, 0, mono16kSamples.size))
        }

        val chunks = ArrayList<ByteArray>()
        val searchStartOffset = (MIN_SPLIT_SEARCH_SECONDS.coerceAtMost(maxChunkSeconds - 2)) * TARGET_SAMPLE_RATE_HZ
        val windowSamples = (TARGET_SAMPLE_RATE_HZ * WINDOW_MS) / 1000

        var start = 0
        while (start < mono16kSamples.size) {
            val remaining = mono16kSamples.size - start
            if (remaining <= maxSamples) {
                chunks.add(wrapMono16kWav(mono16kSamples, start, mono16kSamples.size))
                break
            }

            // Search for the lowest-energy 200ms window in [start + 24s, start + 30s]
            val searchFrom = (start + searchStartOffset).coerceAtMost(start + maxSamples - windowSamples)
            val searchUntil = start + maxSamples - windowSamples
            var bestCut = start + maxSamples
            var bestEnergy = Double.MAX_VALUE

            var pos = searchFrom
            while (pos <= searchUntil) {
                var sumAbs = 0.0
                for (i in pos until (pos + windowSamples)) {
                    sumAbs += abs(mono16kSamples[i].toInt())
                }
                val avg = sumAbs / windowSamples
                if (avg < bestEnergy) {
                    bestEnergy = avg
                    bestCut = pos + (windowSamples / 2)
                }
                pos += windowSamples / 2
            }

            chunks.add(wrapMono16kWav(mono16kSamples, start, bestCut))
            start = bestCut
        }
        return chunks
    }

    fun wrapMono16kWav(samples: ShortArray, startInclusive: Int, endExclusive: Int): ByteArray {
        val count = (endExclusive - startInclusive).coerceAtLeast(0)
        val dataBytes = count * 2
        val totalSize = 44 + dataBytes
        val out = ByteArray(totalSize)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        bb.put('R'.code.toByte())
        bb.put('I'.code.toByte())
        bb.put('F'.code.toByte())
        bb.put('F'.code.toByte())
        bb.putInt(36 + dataBytes)
        bb.put('W'.code.toByte())
        bb.put('A'.code.toByte())
        bb.put('V'.code.toByte())
        bb.put('E'.code.toByte())

        bb.put('f'.code.toByte())
        bb.put('m'.code.toByte())
        bb.put('t'.code.toByte())
        bb.put(' '.code.toByte())
        bb.putInt(16) // PCM fmt chunk size
        bb.putShort(1) // Linear PCM
        bb.putShort(1) // Mono
        bb.putInt(TARGET_SAMPLE_RATE_HZ)
        bb.putInt(TARGET_SAMPLE_RATE_HZ * 2) // Byte rate
        bb.putShort(2) // Block align
        bb.putShort(16) // Bits per sample

        bb.put('d'.code.toByte())
        bb.put('a'.code.toByte())
        bb.put('t'.code.toByte())
        bb.put('a'.code.toByte())
        bb.putInt(dataBytes)

        for (i in startInclusive until endExclusive) {
            bb.putShort(samples[i])
        }
        return out
    }

    fun resampleLinear(monoSource: FloatArray, sourceRateHz: Int, targetRateHz: Int): ShortArray {
        if (monoSource.isEmpty() || sourceRateHz <= 0 || targetRateHz <= 0) return ShortArray(0)
        if (sourceRateHz == targetRateHz) {
            return ShortArray(monoSource.size) { i -> floatToShort(monoSource[i]) }
        }
        val ratio = sourceRateHz.toDouble() / targetRateHz.toDouble()
        val outLen = ((monoSource.size.toDouble() / ratio).toInt()).coerceAtLeast(1)
        val out = ShortArray(outLen)
        val lastIdx = monoSource.size - 1
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, lastIdx)
            val idx1 = min(idx0 + 1, lastIdx)
            val frac = (srcPos - idx0).toFloat()
            val sample = monoSource[idx0] * (1f - frac) + monoSource[idx1] * frac
            out[i] = floatToShort(sample)
        }
        return out
    }

    private fun decodeWavToMono16k(file: File): ShortArray {
        val info = WavHeaderWriter.parseHeader(file) ?: return ShortArray(0)
        if (info.dataSizeBytes <= 0L || info.bytesPerFrame <= 0) return ShortArray(0)

        val frameCount = (info.dataSizeBytes / info.bytesPerFrame.toLong()).toInt()
        if (frameCount <= 0) return ShortArray(0)

        val monoFloat = FloatArray(frameCount)
        val channels = info.channels.coerceAtLeast(1)

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(info.dataOffset)
            val raw = ByteArray(info.dataSizeBytes.toInt())
            raf.readFully(raw)

            when {
                info.formatTag == 3 && info.bitsPerSample == 32 -> {
                    val fb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    for (f in 0 until frameCount) {
                        var sum = 0f
                        for (c in 0 until channels) {
                            sum += fb.get(f * channels + c)
                        }
                        monoFloat[f] = sum / channels
                    }
                }

                info.formatTag == 1 && info.bitsPerSample == 24 -> {
                    var offset = 0
                    for (f in 0 until frameCount) {
                        var sum = 0f
                        for (c in 0 until channels) {
                            val b0 = raw[offset].toInt() and 0xFF
                            val b1 = raw[offset + 1].toInt() and 0xFF
                            val b2 = raw[offset + 2].toInt()
                            val sample24 = (b2 shl 16) or (b1 shl 8) or b0
                            sum += sample24 / 8_388_608f
                            offset += 3
                        }
                        monoFloat[f] = sum / channels
                    }
                }

                info.formatTag == 1 && info.bitsPerSample == 16 -> {
                    val sb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    for (f in 0 until frameCount) {
                        var sum = 0f
                        for (c in 0 until channels) {
                            sum += sb.get(f * channels + c) / 32768f
                        }
                        monoFloat[f] = sum / channels
                    }
                }

                else -> return ShortArray(0)
            }
        }

        return resampleLinear(monoFloat, info.sampleRateHz, TARGET_SAMPLE_RATE_HZ)
    }

    private fun decodeCompressedToMono16k(file: File): ShortArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (trackIndex < 0 || trackFormat == null) return ShortArray(0)
            extractor.selectTrack(trackIndex)

            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return ShortArray(0)
            var sampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val pcmBytes = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex) ?: continue
                        val read = extractor.readSampleData(inBuf, 0)
                        if (read < 0) {
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, read, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            val chunk = ByteArray(bufferInfo.size)
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            outBuf.get(chunk)
                            pcmBytes.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }

                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }

            val raw = pcmBytes.toByteArray()
            if (raw.size < 2) return ShortArray(0)
            val totalShorts = raw.size / 2
            val ch = channels.coerceAtLeast(1)
            val frames = totalShorts / ch
            val sb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val monoFloat = FloatArray(frames)
            for (f in 0 until frames) {
                var sum = 0f
                for (c in 0 until ch) {
                    sum += sb.get(f * ch + c) / 32768f
                }
                monoFloat[f] = sum / ch
            }
            return resampleLinear(monoFloat, sampleRate, TARGET_SAMPLE_RATE_HZ)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun floatToShort(value: Float): Short {
        val clamped = value.coerceIn(-1f, 1f)
        return (clamped * 32767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
