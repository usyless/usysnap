package uk.usyless.usysnap.ai

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.CancellationException
import uk.usyless.usysnap.audio.WavHeaderWriter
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
    private const val STREAM_BLOCK_BYTES = 64 * 1024
    private const val MAX_DECODER_STALL_LOOPS = 500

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
        if (info.dataSizeBytes <= 0L || info.bytesPerFrame <= 0 || info.sampleRateHz <= 0 || info.channels <= 0) {
            return ShortArray(0)
        }

        val isFloat32 = info.formatTag == 3 && info.bitsPerSample == 32
        val isPcm24 = info.formatTag == 1 && info.bitsPerSample == 24
        val isPcm16 = info.formatTag == 1 && info.bitsPerSample == 16
        if (!isFloat32 && !isPcm24 && !isPcm16) return ShortArray(0)

        val totalFrames = info.dataSizeBytes / info.bytesPerFrame.toLong()
        if (totalFrames <= 0L) return ShortArray(0)

        val channels = info.channels
        val invChannels = 1f / channels.toFloat()
        val expectedOutLen = ((totalFrames.toDouble() * TARGET_SAMPLE_RATE_HZ.toDouble() / info.sampleRateHz.toDouble())
            .toLong()).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val resampler = StreamingMonoResampler(
            sourceRateHz = info.sampleRateHz,
            targetRateHz = TARGET_SAMPLE_RATE_HZ,
            initialCapacity = expectedOutLen,
        )

        val framesPerChunk = (STREAM_BLOCK_BYTES / info.bytesPerFrame).coerceAtLeast(1)
        val rawBuf = ByteArray(framesPerChunk * info.bytesPerFrame)
        val bb = ByteBuffer.wrap(rawBuf).order(ByteOrder.LITTLE_ENDIAN)

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(info.dataOffset)
            var remainingFrames = totalFrames

            while (remainingFrames > 0L) {
                if (Thread.currentThread().isInterrupted) {
                    throw CancellationException("Audio decoding cancelled")
                }
                val batchFrames = minOf(remainingFrames, framesPerChunk.toLong()).toInt()
                val bytesToRead = batchFrames * info.bytesPerFrame
                raf.readFully(rawBuf, 0, bytesToRead)

                when {
                    isFloat32 -> {
                        var offset = 0
                        for (f in 0 until batchFrames) {
                            var sum = 0f
                            for (c in 0 until channels) {
                                sum += bb.getFloat(offset)
                                offset += 4
                            }
                            resampler.pushSample(sum * invChannels)
                        }
                    }

                    isPcm24 -> {
                        var offset = 0
                        for (f in 0 until batchFrames) {
                            var sum = 0f
                            for (c in 0 until channels) {
                                val b0 = rawBuf[offset].toInt() and 0xFF
                                val b1 = rawBuf[offset + 1].toInt() and 0xFF
                                val b2 = rawBuf[offset + 2].toInt()
                                val sample24 = (b2 shl 16) or (b1 shl 8) or b0
                                sum += sample24 / 8_388_608f
                                offset += 3
                            }
                            resampler.pushSample(sum * invChannels)
                        }
                    }

                    else -> {
                        var offset = 0
                        for (f in 0 until batchFrames) {
                            var sum = 0f
                            for (c in 0 until channels) {
                                val lo = rawBuf[offset].toInt() and 0xFF
                                val hi = rawBuf[offset + 1].toInt()
                                val sample16 = (hi shl 8) or lo
                                sum += sample16 / 32768f
                                offset += 2
                            }
                            resampler.pushSample(sum * invChannels)
                        }
                    }
                }
                remainingFrames -= batchFrames.toLong()
            }
        }

        return resampler.finish()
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
            val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                runCatching { trackFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            } else {
                0L
            }
            val estimatedShorts = if (durationUs > 0L) {
                ((durationUs.toDouble() / 1_000_000.0) * TARGET_SAMPLE_RATE_HZ.toDouble())
                    .toLong()
                    .coerceIn(TARGET_SAMPLE_RATE_HZ.toLong(), 64_000_000L)
                    .toInt()
            } else {
                TARGET_SAMPLE_RATE_HZ * 30
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val blockBuf = ByteArray(STREAM_BLOCK_BYTES)
            var carryLen = 0
            val completedSegments = ArrayList<ShortArray>()
            var resampler: StreamingMonoResampler? = null
            var resamplerSampleRate = 0

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var consecutiveIdleLoops = 0

            while (!outputDone) {
                if (Thread.currentThread().isInterrupted) {
                    throw CancellationException("Audio decoding cancelled")
                }
                var madeProgress = false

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
                        madeProgress = true
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex >= 0 -> {
                        madeProgress = true
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0 && sampleRate > 0) {
                            val ch = channels.coerceAtLeast(1)
                            val frameBytes = ch * 2
                            val invCh = 1f / ch.toFloat()
                            val activeResampler = resampler ?: StreamingMonoResampler(
                                sourceRateHz = sampleRate,
                                targetRateHz = TARGET_SAMPLE_RATE_HZ,
                                initialCapacity = estimatedShorts,
                            ).also {
                                resampler = it
                                resamplerSampleRate = sampleRate
                            }

                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)

                            while (outBuf.hasRemaining()) {
                                val space = blockBuf.size - carryLen
                                val toRead = minOf(outBuf.remaining(), space)
                                outBuf.get(blockBuf, carryLen, toRead)
                                val totalBytes = carryLen + toRead
                                val completeFrames = totalBytes / frameBytes
                                val consumedBytes = completeFrames * frameBytes

                                var offset = 0
                                for (f in 0 until completeFrames) {
                                    var sum = 0f
                                    for (c in 0 until ch) {
                                        val lo = blockBuf[offset].toInt() and 0xFF
                                        val hi = blockBuf[offset + 1].toInt()
                                        val sample16 = (hi shl 8) or lo
                                        sum += sample16 / 32768f
                                        offset += 2
                                    }
                                    activeResampler.pushSample(sum * invCh)
                                }

                                val leftover = totalBytes - consumedBytes
                                if (leftover > 0) {
                                    System.arraycopy(blockBuf, consumedBytes, blockBuf, 0, leftover)
                                }
                                carryLen = leftover
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }

                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        madeProgress = true
                        val outFmt = codec.outputFormat
                        val newSampleRate = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } else {
                            sampleRate
                        }
                        val newChannels = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        } else {
                            channels
                        }
                        val currentResampler = resampler
                        if (currentResampler != null && (newSampleRate != resamplerSampleRate || newChannels != channels)) {
                            val finished = currentResampler.finish()
                            if (finished.isNotEmpty()) {
                                completedSegments.add(finished)
                            }
                            resampler = null
                            carryLen = 0
                        }
                        sampleRate = newSampleRate
                        channels = newChannels
                    }
                }

                if (madeProgress) {
                    consecutiveIdleLoops = 0
                } else {
                    consecutiveIdleLoops += 1
                    if (consecutiveIdleLoops >= MAX_DECODER_STALL_LOOPS) {
                        break
                    }
                }
            }

            val tail = resampler?.finish()
            if (completedSegments.isEmpty()) {
                return tail ?: ShortArray(0)
            }
            if (tail != null && tail.isNotEmpty()) {
                completedSegments.add(tail)
            }
            val totalLen = completedSegments.sumOf { it.size }
            val merged = ShortArray(totalLen)
            var dst = 0
            for (seg in completedSegments) {
                System.arraycopy(seg, 0, merged, dst, seg.size)
                dst += seg.size
            }
            return merged
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Incrementally downsamples (or upsamples) mono float samples directly into a 16-bit
     * [ShortArray] with O(1) working memory instead of buffering the full source PCM in heap.
     */
    internal class StreamingMonoResampler(
        private val sourceRateHz: Int,
        private val targetRateHz: Int = TARGET_SAMPLE_RATE_HZ,
        initialCapacity: Int = TARGET_SAMPLE_RATE_HZ,
    ) {
        private var out = ShortArray(initialCapacity.coerceAtLeast(1024))
        private var size = 0
        private val ratio = sourceRateHz.toDouble() / targetRateHz.toDouble()
        private val isPassthrough = sourceRateHz == targetRateHz

        private var globalFrameIndex = 0L
        private var hasPrevSample = false
        private var prevSample = 0f
        private var nextOutIdx = 0L

        fun pushSample(sample: Float) {
            if (isPassthrough) {
                append(floatToShort(sample))
                globalFrameIndex += 1L
                nextOutIdx += 1L
                return
            }

            val currIdx = globalFrameIndex
            if (!hasPrevSample) {
                prevSample = sample
                hasPrevSample = true
                globalFrameIndex = 1L
                return
            }

            while (true) {
                val srcPos = nextOutIdx * ratio
                val idx0 = srcPos.toLong()
                if (idx0 < currIdx) {
                    val frac = (srcPos - idx0).toFloat()
                    val interp = prevSample * (1f - frac) + sample * frac
                    append(floatToShort(interp))
                    nextOutIdx += 1L
                } else {
                    break
                }
            }

            prevSample = sample
            globalFrameIndex = currIdx + 1L
        }

        fun finish(): ShortArray {
            if (globalFrameIndex == 0L) return ShortArray(0)
            if (!isPassthrough) {
                val expectedOutLen = ((globalFrameIndex.toDouble() / ratio).toLong())
                    .coerceIn(1L, Int.MAX_VALUE.toLong())
                    .toInt()
                val tail = floatToShort(prevSample)
                while (nextOutIdx < expectedOutLen.toLong()) {
                    append(tail)
                    nextOutIdx += 1L
                }
                if (size > expectedOutLen) {
                    size = expectedOutLen
                }
            }
            return if (size == out.size) out else out.copyOf(size)
        }

        private fun append(sample: Short) {
            if (size == out.size) {
                val nextCap = (out.size.toLong() * 2L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .coerceAtLeast(size.toLong() + 1L)
                    .toInt()
                out = out.copyOf(nextCap)
            }
            out[size++] = sample
        }
    }

    internal fun floatToShort(value: Float): Short {
        if (value.isNaN()) return 0
        val clamped = value.coerceIn(-1f, 1f)
        return (clamped * 32767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
