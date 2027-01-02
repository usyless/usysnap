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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Decodes any UsySnap recording (32-bit float WAV, 24-bit PCM WAV, 16-bit PCM WAV, or AAC M4A)
 * into 16 kHz mono 32-bit float with 6th-order Butterworth anti-aliasing downsampling, optionally
 * runs [AudioSpeechEnhancer] (HPF, gentle Wiener denoising, adaptive de-muffle vocal clarity EQ,
 * soft-knee leveling, -18 dBFS RMS normalization, soft limiting, and silence trimming), and splits
 * into <=30-second 16-bit PCM WAV segments for Gemma 4 E4B ASR.
 *
 * Splits prefer quiet frames in the 22s..30s window so speech is not cut mid-word.
 */
object AudioChunker {

    const val TARGET_SAMPLE_RATE_HZ = 16_000
    const val MAX_CHUNK_SECONDS = 30
    private const val MIN_SPLIT_SEARCH_SECONDS = 22
    private const val WINDOW_MS = 200
    private const val STREAM_BLOCK_BYTES = 64 * 1024
    private const val MAX_DECODER_STALL_LOOPS = 500
    private const val SPLIT_EDGE_FADE_SAMPLES = 80 // 5 ms fade at chunk cuts

    data class PreparedTranscriptionAudio(
        val wavChunks: List<ByteArray>,
        val hasDecodableAudio: Boolean,
        val metrics: AudioSpeechEnhancer.EnhancementMetrics? = null,
    )

    data class PreparedFloatAudio(
        val mono16kSamples: FloatArray,
        val hasDecodableAudio: Boolean,
        val metrics: AudioSpeechEnhancer.EnhancementMetrics? = null,
    )

    /**
     * Decodes any UsySnap recording (WAV/M4A) into 16 kHz mono 32-bit float samples for
     * Parakeet TDT ASR, optionally running [AudioSpeechEnhancer] to level quiet `UNPROCESSED`
     * mic captures and trim dead silence before 5-second sliding-window framing.
     */
    fun decodeToMono16kFloatForAsr(
        file: File,
        enhanceSpeech: Boolean = true,
    ): PreparedFloatAudio {
        val mono16kFloat = if (file.name.endsWith(".wav", ignoreCase = true)) {
            decodeWavToMono16kFloat(file, antiAlias = true)
        } else {
            decodeCompressedToMono16kFloat(file, antiAlias = true)
        }
        if (mono16kFloat.isEmpty()) {
            return PreparedFloatAudio(
                mono16kSamples = FloatArray(0),
                hasDecodableAudio = false,
                metrics = null,
            )
        }
        if (!enhanceSpeech) {
            return PreparedFloatAudio(
                mono16kSamples = mono16kFloat,
                hasDecodableAudio = true,
                metrics = null,
            )
        }
        val enhanced = AudioSpeechEnhancer.enhance(mono16kFloat)
        return PreparedFloatAudio(
            mono16kSamples = enhanced.samples,
            hasDecodableAudio = true,
            metrics = enhanced.metrics,
        )
    }

    fun decodeAndChunkForTranscription(
        file: File,
        maxChunkSeconds: Int = MAX_CHUNK_SECONDS,
        enhanceSpeech: Boolean = true,
    ): PreparedTranscriptionAudio {
        val mono16kFloat = if (file.name.endsWith(".wav", ignoreCase = true)) {
            decodeWavToMono16kFloat(file, antiAlias = true)
        } else {
            decodeCompressedToMono16kFloat(file, antiAlias = true)
        }
        if (mono16kFloat.isEmpty()) {
            return PreparedTranscriptionAudio(
                wavChunks = emptyList(),
                hasDecodableAudio = false,
                metrics = null,
            )
        }

        if (!enhanceSpeech) {
            val rawShorts = floatArrayToShortArray(mono16kFloat)
            return PreparedTranscriptionAudio(
                wavChunks = splitPcmIntoWavChunks(rawShorts, maxChunkSeconds, skipSilentChunks = false),
                hasDecodableAudio = true,
                metrics = null,
            )
        }

        val enhanced = AudioSpeechEnhancer.enhance(mono16kFloat)
        if (enhanced.samples.isEmpty()) {
            return PreparedTranscriptionAudio(
                wavChunks = emptyList(),
                hasDecodableAudio = true,
                metrics = enhanced.metrics,
            )
        }
        val enhancedShorts = floatArrayToShortArray(enhanced.samples)
        val chunks = splitPcmIntoWavChunks(
            mono16kSamples = enhancedShorts,
            maxChunkSeconds = maxChunkSeconds,
            skipSilentChunks = true,
        )
        return PreparedTranscriptionAudio(
            wavChunks = chunks,
            hasDecodableAudio = true,
            metrics = enhanced.metrics,
        )
    }

    fun decodeAndChunkToWav(
        file: File,
        maxChunkSeconds: Int = MAX_CHUNK_SECONDS,
        enhanceSpeech: Boolean = true,
    ): List<ByteArray> = decodeAndChunkForTranscription(file, maxChunkSeconds, enhanceSpeech).wavChunks

    /**
     * Pure Kotlin chunker: splits 16 kHz mono 16-bit PCM into valid RIFF/WAVE byte arrays
     * each at most [maxChunkSeconds] long.
     */
    fun splitPcmIntoWavChunks(
        mono16kSamples: ShortArray,
        maxChunkSeconds: Int = MAX_CHUNK_SECONDS,
        skipSilentChunks: Boolean = false,
    ): List<ByteArray> {
        if (mono16kSamples.isEmpty()) return emptyList()
        val clampedMaxSec = maxChunkSeconds.coerceAtLeast(5)
        val maxSamples = clampedMaxSec * TARGET_SAMPLE_RATE_HZ
        if (mono16kSamples.size <= maxSamples) {
            return listOf(wrapMono16kWav(mono16kSamples, 0, mono16kSamples.size))
        }

        val slices = ArrayList<ShortArray>()
        val searchStartSec = MIN_SPLIT_SEARCH_SECONDS.coerceAtMost(clampedMaxSec - 2)
        val searchStartOffset = searchStartSec * TARGET_SAMPLE_RATE_HZ
        val windowSamples = (TARGET_SAMPLE_RATE_HZ * WINDOW_MS) / 1000

        var start = 0
        while (start < mono16kSamples.size) {
            val remaining = mono16kSamples.size - start
            if (remaining <= maxSamples) {
                slices.add(extractSliceWithFade(mono16kSamples, start, mono16kSamples.size, fadeStart = start > 0, fadeEnd = false))
                break
            }

            // Search for the lowest-energy 200ms window in [start + 22s, start + 30s]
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

            slices.add(extractSliceWithFade(mono16kSamples, start, bestCut, fadeStart = start > 0, fadeEnd = true))
            start = bestCut
        }

        val keptSlices = if (skipSilentChunks && slices.size > 1) {
            val speechSlices = slices.filter { AudioSpeechEnhancer.hasSpeechActivity(it) }
            speechSlices.ifEmpty { listOf(slices.first()) }
        } else {
            slices
        }

        return keptSlices.map { slice -> wrapMono16kWav(slice, 0, slice.size) }
    }

    private fun extractSliceWithFade(
        samples: ShortArray,
        startInclusive: Int,
        endExclusive: Int,
        fadeStart: Boolean,
        fadeEnd: Boolean,
    ): ShortArray {
        val slice = samples.copyOfRange(startInclusive, endExclusive)
        val fadeLen = min(SPLIT_EDGE_FADE_SAMPLES, slice.size / 4)
        if (fadeLen <= 1) return slice
        if (fadeStart) {
            for (i in 0 until fadeLen) {
                val g = 0.5 * (1.0 - cos(PI * i / fadeLen))
                slice[i] = (slice[i] * g).roundToInt().toShort()
            }
        }
        if (fadeEnd) {
            for (i in 0 until fadeLen) {
                val g = 0.5 * (1.0 - cos(PI * i / fadeLen))
                val idx = slice.size - 1 - i
                slice[idx] = (slice[idx] * g).roundToInt().toShort()
            }
        }
        return slice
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
            return floatArrayToShortArray(monoSource)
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

    fun resampleAntiAliasedFloat(monoSource: FloatArray, sourceRateHz: Int, targetRateHz: Int): FloatArray {
        if (monoSource.isEmpty() || sourceRateHz <= 0 || targetRateHz <= 0) return FloatArray(0)
        val resampler = StreamingMonoResampler(
            sourceRateHz = sourceRateHz,
            targetRateHz = targetRateHz,
            initialCapacity = ((monoSource.size.toDouble() * targetRateHz / sourceRateHz).toInt()).coerceAtLeast(64),
            antiAlias = true,
        )
        for (s in monoSource) {
            resampler.pushSample(s)
        }
        return resampler.finishFloat()
    }

    private fun decodeWavToMono16kFloat(file: File, antiAlias: Boolean): FloatArray {
        val info = WavHeaderWriter.parseHeader(file) ?: return FloatArray(0)
        if (info.dataSizeBytes <= 0L || info.bytesPerFrame <= 0 || info.sampleRateHz <= 0 || info.channels <= 0) {
            return FloatArray(0)
        }

        val isFloat32 = info.formatTag == 3 && info.bitsPerSample == 32
        val isPcm24 = info.formatTag == 1 && info.bitsPerSample == 24
        val isPcm16 = info.formatTag == 1 && info.bitsPerSample == 16
        if (!isFloat32 && !isPcm24 && !isPcm16) return FloatArray(0)

        val totalFrames = info.dataSizeBytes / info.bytesPerFrame.toLong()
        if (totalFrames <= 0L) return FloatArray(0)

        val channels = info.channels
        val invChannels = 1f / channels.toFloat()
        val expectedOutLen = ((totalFrames.toDouble() * TARGET_SAMPLE_RATE_HZ.toDouble() / info.sampleRateHz.toDouble())
            .toLong()).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val resampler = StreamingMonoResampler(
            sourceRateHz = info.sampleRateHz,
            targetRateHz = TARGET_SAMPLE_RATE_HZ,
            initialCapacity = expectedOutLen,
            antiAlias = antiAlias,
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

        return resampler.finishFloat()
    }

    private fun decodeCompressedToMono16kFloat(file: File, antiAlias: Boolean): FloatArray {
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
            if (trackIndex < 0 || trackFormat == null) return FloatArray(0)
            extractor.selectTrack(trackIndex)

            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return FloatArray(0)
            var sampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                runCatching { trackFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
            } else {
                0L
            }
            val estimatedSamples = if (durationUs > 0L) {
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
            val completedSegments = ArrayList<FloatArray>()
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
                                initialCapacity = estimatedSamples,
                                antiAlias = antiAlias,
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
                            val finished = currentResampler.finishFloat()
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

            val tail = resampler?.finishFloat()
            if (completedSegments.isEmpty()) {
                return tail ?: FloatArray(0)
            }
            if (tail != null && tail.isNotEmpty()) {
                completedSegments.add(tail)
            }
            val totalLen = completedSegments.sumOf { it.size }
            val merged = FloatArray(totalLen)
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
     * Incrementally downsamples (or upsamples) mono float samples directly into a 32-bit float
     * buffer with O(1) working state, applying a 6th-order Butterworth anti-aliasing low-pass
     * filter before decimation when [antiAlias] is enabled and [sourceRateHz] > [targetRateHz].
     */
    internal class StreamingMonoResampler(
        private val sourceRateHz: Int,
        private val targetRateHz: Int = TARGET_SAMPLE_RATE_HZ,
        initialCapacity: Int = TARGET_SAMPLE_RATE_HZ,
        antiAlias: Boolean = true,
    ) {
        private var out = FloatArray(initialCapacity.coerceAtLeast(1024))
        private var size = 0
        private val ratio = sourceRateHz.toDouble() / targetRateHz.toDouble()
        private val isPassthrough = sourceRateHz == targetRateHz
        private val antiAliasFilter: AntiAliasingFilter? = if (antiAlias && sourceRateHz > targetRateHz) {
            AntiAliasingFilter(
                cutoffHz = targetRateHz * 0.45, // 7.2 kHz for 16 kHz target -> crisp speech, strong >8 kHz rejection
                sampleRateHz = sourceRateHz.toDouble(),
            )
        } else {
            null
        }

        private var globalFrameIndex = 0L
        private var hasPrevSample = false
        private var prevSample = 0f
        private var nextOutIdx = 0L

        fun pushSample(sample: Float) {
            val clean = if (sample.isFinite()) sample else 0f
            val filtered = antiAliasFilter?.processSample(clean) ?: clean

            if (isPassthrough) {
                append(filtered)
                globalFrameIndex += 1L
                nextOutIdx += 1L
                return
            }

            val currIdx = globalFrameIndex
            if (!hasPrevSample) {
                prevSample = filtered
                hasPrevSample = true
                globalFrameIndex = 1L
                return
            }

            while (true) {
                val srcPos = nextOutIdx * ratio
                val idx0 = srcPos.toLong()
                if (idx0 < currIdx) {
                    val frac = (srcPos - idx0).toFloat()
                    val interp = prevSample * (1f - frac) + filtered * frac
                    append(interp)
                    nextOutIdx += 1L
                } else {
                    break
                }
            }

            prevSample = filtered
            globalFrameIndex = currIdx + 1L
        }

        fun finishFloat(): FloatArray {
            if (globalFrameIndex == 0L) return FloatArray(0)
            if (!isPassthrough) {
                val expectedOutLen = ((globalFrameIndex.toDouble() / ratio).toLong())
                    .coerceIn(1L, Int.MAX_VALUE.toLong())
                    .toInt()
                val tail = prevSample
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

        fun finish(): ShortArray = floatArrayToShortArray(finishFloat())

        private fun append(sample: Float) {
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

    internal fun floatArrayToShortArray(samples: FloatArray): ShortArray =
        ShortArray(samples.size) { i -> floatToShort(samples[i]) }

    internal fun floatToShort(value: Float): Short {
        if (value.isNaN()) return 0
        val clamped = value.coerceIn(-1f, 1f)
        return (clamped * 32767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
