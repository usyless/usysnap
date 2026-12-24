package uk.usyless.usysnap.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.RandomAccessFile

data class PlaybackState(
    val noteId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
) {
    val progress: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Native [AudioTrack]-based WAV player supporting 16-bit PCM, 24-bit packed PCM,
 * and 32-bit IEEE Float WAV files with accurate seeking.
 */
class WavAudioPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var playJob: Job? = null
    private var currentFile: File? = null
    private var currentInfo: ParsedWavInfo? = null

    suspend fun togglePlay(noteId: String, file: File) {
        val current = _state.value
        if (current.noteId == noteId && current.isPlaying) {
            stop()
            return
        }
        playFrom(noteId, file, startFraction = 0f)
    }

    suspend fun seekTo(noteId: String, file: File, fraction: Float) {
        playFrom(noteId, file, startFraction = fraction.coerceIn(0f, 1f))
    }

    suspend fun stop() = mutex.withLock {
        playJob?.cancelAndJoin()
        playJob = null
        currentFile = null
        currentInfo = null
        _state.value = PlaybackState()
    }

    private suspend fun playFrom(noteId: String, file: File, startFraction: Float) {
        mutex.withLock {
            playJob?.cancelAndJoin()
            playJob = null

            val info = WavHeaderWriter.parseHeader(file) ?: run {
                _state.value = PlaybackState()
                return@withLock
            }

            val audioEncoding = when {
                info.formatTag == 3 && info.bitsPerSample == 32 -> AudioFormat.ENCODING_PCM_FLOAT
                info.formatTag == 1 && info.bitsPerSample == 24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                info.formatTag == 1 && info.bitsPerSample == 16 -> AudioFormat.ENCODING_PCM_16BIT
                else -> return@withLock
            }
            val channelOut = if (info.channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(info.sampleRateHz, channelOut, audioEncoding)
            if (minBuf <= 0) return@withLock

            currentFile = file
            currentInfo = info

            val startByteRaw = (info.dataSizeBytes * startFraction).toLong()
            val frameSize = info.bytesPerFrame.coerceAtLeast(1).toLong()
            val alignedStartByte = (startByteRaw / frameSize) * frameSize
            val initialPosMs = if (info.dataSizeBytes > 0L) {
                (alignedStartByte * info.durationMs) / info.dataSizeBytes
            } else {
                0L
            }

            _state.value = PlaybackState(
                noteId = noteId,
                isPlaying = true,
                positionMs = initialPosMs,
                durationMs = info.durationMs,
            )

            playJob = scope.launch {
                var track: AudioTrack? = null
                try {
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(audioEncoding)
                                .setSampleRate(info.sampleRateHz)
                                .setChannelMask(channelOut)
                                .build(),
                        )
                        .setBufferSizeInBytes(maxOf(minBuf * 2, 8192))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    track.play()

                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(info.dataOffset + alignedStartByte)
                        val buffer = ByteArray(((maxOf(minBuf, 4096)) / info.bytesPerFrame) * info.bytesPerFrame)
                        var remaining = (info.dataSizeBytes - alignedStartByte).coerceAtLeast(0L)
                        var playedBytes = alignedStartByte

                        while (isActive && remaining > 0L) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = raf.read(buffer, 0, toRead)
                            if (read <= 0) break
                            val written = track.write(buffer, 0, read, AudioTrack.WRITE_BLOCKING)
                            if (written <= 0) break
                            remaining -= written.toLong()
                            playedBytes += written.toLong()
                            val posMs = if (info.dataSizeBytes > 0L) {
                                (playedBytes * info.durationMs) / info.dataSizeBytes
                            } else {
                                0L
                            }
                            _state.value = PlaybackState(
                                noteId = noteId,
                                isPlaying = true,
                                positionMs = posMs,
                                durationMs = info.durationMs,
                            )
                        }
                    }
                } catch (_: Exception) {
                    // Playback cancelled or interrupted
                } finally {
                    try { track?.stop() } catch (_: Exception) {}
                    try { track?.release() } catch (_: Exception) {}
                    if (_state.value.noteId == noteId) {
                        _state.value = PlaybackState()
                    }
                }
            }
        }
    }
}
