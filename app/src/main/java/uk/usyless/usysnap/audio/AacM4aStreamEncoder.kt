package uk.usyless.usysnap.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File

/**
 * Real-time streaming PCM-16 -> AAC-LC encoder writing directly to an `.m4a` (MP4) container
 * using Android's hardware/native [MediaCodec] + [MediaMuxer].
 *
 * Keeps [android.media.AudioRecord] as the capture source so UNPROCESSED/CAMCORDER selection,
 * preferred mic routing, and live amplitude metering work identically for both WAV and AAC.
 */
class AacM4aStreamEncoder(
    outputFile: File,
    private val sampleRateHz: Int,
    private val channelCount: Int,
    bitrateBps: Int,
    maxInputBytes: Int,
) : AutoCloseable {

    private val codec: MediaCodec
    private val muxer: MediaMuxer
    private val bufferInfo = MediaCodec.BufferInfo()
    private val bytesPerFrame: Int = channelCount * 2

    private var trackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var wroteAnySample: Boolean = false
    private var totalFramesQueued: Long = 0L
    private var closed: Boolean = false

    init {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRateHz,
            channelCount,
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(maxInputBytes * 2, 32 * 1024))
        }

        val createdCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var codecStarted = false
        try {
            createdCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            createdCodec.start()
            codecStarted = true
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            codec = createdCodec
        } catch (t: Throwable) {
            if (codecStarted) {
                try { createdCodec.stop() } catch (_: Exception) {}
            }
            try { createdCodec.release() } catch (_: Exception) {}
            throw t
        }
    }

    /**
     * Feeds a chunk of little-endian 16-bit PCM audio bytes into the AAC encoder and drains
     * any ready encoded frames into the M4A muxer.
     */
    fun encodePcm16(pcmBytes: ByteArray, length: Int) {
        if (closed || length <= 0) return
        var offset = 0
        while (offset < length) {
            val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex) ?: continue
                inputBuffer.clear()
                val toCopy = minOf(inputBuffer.remaining(), length - offset)
                val alignedCopy = (toCopy / bytesPerFrame) * bytesPerFrame
                if (alignedCopy > 0) {
                    inputBuffer.put(pcmBytes, offset, alignedCopy)
                    val ptsUs = (totalFramesQueued * 1_000_000L) / sampleRateHz
                    totalFramesQueued += (alignedCopy / bytesPerFrame).toLong()
                    codec.queueInputBuffer(inputIndex, 0, alignedCopy, ptsUs, 0)
                    offset += alignedCopy
                } else {
                    codec.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                    break
                }
            }
            drain(endOfStream = false)
        }
    }

    /**
     * Signals end-of-stream, flushes all remaining encoded AAC frames, and finalizes the M4A file.
     * Returns true only when encoded samples were muxed and the container finalized cleanly.
     */
    fun finish(): Boolean {
        if (closed) return false
        var drainOk = false
        try {
            val ptsUs = (totalFramesQueued * 1_000_000L) / sampleRateHz
            var queuedEos = false
            for (attempt in 0 until 20) {
                val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                if (inputIndex >= 0) {
                    codec.queueInputBuffer(
                        inputIndex,
                        0,
                        0,
                        ptsUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                    queuedEos = true
                    break
                }
                drain(endOfStream = false)
            }
            if (queuedEos) {
                drain(endOfStream = true)
            }
            drainOk = muxerStarted && wroteAnySample
        } catch (e: Exception) {
            Log.e(TAG, "Error finishing AAC stream", e)
            drainOk = false
        }
        val muxerStopOk = closeInternal()
        return drainOk && muxerStopOk
    }

    private fun drain(endOfStream: Boolean) {
        var eosAttempts = 0
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) TIMEOUT_US else 0L)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++eosAttempts > 30) break
                }

                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }

                outIndex >= 0 -> {
                    val outBuffer = codec.getOutputBuffer(outIndex)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (!isConfig && bufferInfo.size > 0 && muxerStarted && outBuffer != null) {
                        outBuffer.position(bufferInfo.offset)
                        outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, outBuffer, bufferInfo)
                        wroteAnySample = true
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (isEos) break
                }
            }
        }
    }

    override fun close() {
        closeInternal()
    }

    private fun closeInternal(): Boolean {
        if (closed) return false
        closed = true
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        var muxerStopOk = false
        if (muxerStarted) {
            muxerStopOk = try {
                muxer.stop()
                true
            } catch (e: Exception) {
                Log.e(TAG, "MediaMuxer.stop() failed", e)
                false
            }
        }
        try { muxer.release() } catch (_: Exception) {}
        return muxerStopOk
    }

    companion object {
        private const val TAG = "AacM4aStreamEncoder"
        private const val TIMEOUT_US = 10_000L
    }
}
