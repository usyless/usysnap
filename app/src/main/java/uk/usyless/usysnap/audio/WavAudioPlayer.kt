package uk.usyless.usysnap.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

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
 * Unified local audio player:
 * - Plays uncompressed WAV files (16-bit PCM, 24-bit packed PCM, and 32-bit IEEE Float) via [AudioTrack].
 * - Plays compressed AAC `.m4a` files natively via [MediaPlayer].
 */
class WavAudioPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var playJob: Job? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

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
        interruptActiveTrack()
        playJob?.cancelAndJoin()
        playJob = null
        _state.value = PlaybackState()
    }

    private fun interruptActiveTrack() {
        activeTrack?.let { track ->
            try {
                track.pause()
                track.flush()
                track.stop()
            } catch (_: Exception) {}
        }
    }

    /**
     * Stops playback on the player's own process-scoped coroutine scope so callers tearing down
     * (e.g. `ViewModel.onCleared()`) can reliably halt playback after their own scope is cancelled.
     */
    fun stopAsync() {
        scope.launch { stop() }
    }

    private suspend fun playFrom(noteId: String, file: File, startFraction: Float) {
        mutex.withLock {
            interruptActiveTrack()
            playJob?.cancelAndJoin()
            playJob = null

            if (!file.exists()) {
                _state.value = PlaybackState()
                return@withLock
            }

            if (!file.name.endsWith(".wav", ignoreCase = true)) {
                playJob = scope.launch { playCompressedM4a(noteId, file, startFraction) }
                return@withLock
            }

            val info = WavHeaderWriter.parseHeader(file) ?: run {
                Log.w(TAG, "Failed to parse WAV header for ${file.name}")
                _state.value = PlaybackState()
                return@withLock
            }

            val isFloat32 = info.formatTag == 3 && info.bitsPerSample == 32
            val audioEncoding = when {
                isFloat32 -> AudioFormat.ENCODING_PCM_FLOAT
                info.formatTag == 1 && info.bitsPerSample == 24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                info.formatTag == 1 && info.bitsPerSample == 16 -> AudioFormat.ENCODING_PCM_16BIT
                else -> {
                    Log.w(TAG, "Unsupported WAV format tag=${info.formatTag} bits=${info.bitsPerSample}")
                    return@withLock
                }
            }
            val channelOut = if (info.channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(info.sampleRateHz, channelOut, audioEncoding)
            if (minBuf <= 0) {
                Log.w(TAG, "AudioTrack.getMinBufferSize failed ($minBuf) for ${info.sampleRateHz}Hz enc=$audioEncoding")
                return@withLock
            }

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
                playWavTrack(
                    noteId = noteId,
                    file = file,
                    info = info,
                    isFloat32 = isFloat32,
                    audioEncoding = audioEncoding,
                    channelOut = channelOut,
                    minBuf = minBuf,
                    alignedStartByte = alignedStartByte,
                )
            }
        }
    }

    private suspend fun playCompressedM4a(noteId: String, file: File, startFraction: Float) {
        var player: MediaPlayer? = null
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(file.absolutePath)
                prepare()
            }
            player = mp
            val durationMs = mp.duration.toLong().coerceAtLeast(1L)
            val seekMs = (durationMs * startFraction).toInt().coerceIn(0, durationMs.toInt())
            if (seekMs > 0) {
                mp.seekTo(seekMs)
            }

            val finished = AtomicBoolean(false)
            mp.setOnCompletionListener { finished.set(true) }

            _state.value = PlaybackState(
                noteId = noteId,
                isPlaying = true,
                positionMs = seekMs.toLong(),
                durationMs = durationMs,
            )
            mp.start()

            while (currentCoroutineContext().isActive && !finished.get()) {
                val pos = try { mp.currentPosition.toLong() } catch (_: Exception) { break }
                _state.value = PlaybackState(
                    noteId = noteId,
                    isPlaying = true,
                    positionMs = pos.coerceIn(0L, durationMs),
                    durationMs = durationMs,
                )
                delay(40L)
            }
        } catch (e: Exception) {
            if (e !is CancellationException) {
                Log.e(TAG, "M4A playback error for ${file.name}", e)
            }
        } finally {
            try { player?.stop() } catch (_: Exception) {}
            try { player?.release() } catch (_: Exception) {}
            if (_state.value.noteId == noteId) {
                _state.value = PlaybackState()
            }
        }
    }

    private suspend fun playWavTrack(
        noteId: String,
        file: File,
        info: ParsedWavInfo,
        isFloat32: Boolean,
        audioEncoding: Int,
        channelOut: Int,
        minBuf: Int,
        alignedStartByte: Long,
    ) {
        var track: AudioTrack? = null
        try {
            val trackBufferBytes = maxOf(minBuf * 2, 8192)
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
                .setBufferSizeInBytes(trackBufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                Log.e(TAG, "AudioTrack failed to initialize for ${file.name}")
                return
            }

            activeTrack = track
            track.play()

            var completedNaturally = false
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(info.dataOffset + alignedStartByte)
                val chunkBytes = ((maxOf(minBuf, 4096)) / info.bytesPerFrame) * info.bytesPerFrame
                val buffer = ByteArray(chunkBytes.coerceAtLeast(info.bytesPerFrame))
                val floatBuf = if (isFloat32) FloatArray(buffer.size / 4) else null
                var remaining = (info.dataSizeBytes - alignedStartByte).coerceAtLeast(0L)
                var playedBytes = alignedStartByte

                while (currentCoroutineContext().isActive && remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val alignedToRead = (toRead / info.bytesPerFrame) * info.bytesPerFrame
                    if (alignedToRead <= 0) break

                    val read = raf.read(buffer, 0, alignedToRead)
                    if (read <= 0) break
                    val validBytes = (read / info.bytesPerFrame) * info.bytesPerFrame
                    if (validBytes <= 0) break

                    val bytesConsumed = if (isFloat32 && floatBuf != null) {
                        val floatCount = validBytes / 4
                        ByteBuffer.wrap(buffer, 0, validBytes)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer()
                            .get(floatBuf, 0, floatCount)
                        val writtenFloats = track.write(floatBuf, 0, floatCount, AudioTrack.WRITE_BLOCKING)
                        if (writtenFloats <= 0) {
                            Log.e(TAG, "AudioTrack float write failed: $writtenFloats")
                            break
                        }
                        writtenFloats * 4
                    } else {
                        val writtenBytes = track.write(buffer, 0, validBytes, AudioTrack.WRITE_BLOCKING)
                        if (writtenBytes <= 0) {
                            Log.e(TAG, "AudioTrack byte write failed: $writtenBytes")
                            break
                        }
                        writtenBytes
                    }

                    remaining -= bytesConsumed.toLong()
                    playedBytes += bytesConsumed.toLong()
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
                completedNaturally = currentCoroutineContext().isActive && remaining <= 0L
            }

            if (completedNaturally) {
                val bytesPerSec = info.sampleRateHz.toLong() * info.bytesPerFrame.toLong()
                val drainMs = if (bytesPerSec > 0L) {
                    ((trackBufferBytes * 1000L) / bytesPerSec).coerceIn(60L, 400L)
                } else {
                    120L
                }
                try { track.stop() } catch (_: Exception) {}
                delay(drainMs)
            } else {
                try {
                    track.pause()
                    track.flush()
                    track.stop()
                } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            if (e !is CancellationException) {
                Log.e(TAG, "Playback error for ${file.name}", e)
            }
        } finally {
            if (activeTrack === track) {
                activeTrack = null
            }
            try { track?.release() } catch (_: Exception) {}
            if (_state.value.noteId == noteId) {
                _state.value = PlaybackState()
            }
        }
    }

    companion object {
        private const val TAG = "WavAudioPlayer"
    }
}
