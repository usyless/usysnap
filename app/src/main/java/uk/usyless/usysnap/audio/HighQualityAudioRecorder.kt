package uk.usyless.usysnap.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Process
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.AudioEncodingOption
import uk.usyless.usysnap.data.AudioSourceOption
import uk.usyless.usysnap.data.ChannelModeOption
import uk.usyless.usysnap.data.TimelineRepository
import uk.usyless.usysnap.data.VoiceNote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

data class LiveRecordingState(
    val isRecording: Boolean = false,
    val startedAtEpochMs: Long = 0L,
    val elapsedMs: Long = 0L,
    val amplitude: Float = 0f,
    val activeSource: AudioSourceOption? = null,
    val activeSampleRateHz: Int = 0,
    val activeEncoding: AudioEncodingOption? = null,
    val activeChannelCount: Int = 0,
    val lastError: String? = null,
)

private data class ResolvedAudioConfig(
    val source: AudioSourceOption,
    val sampleRateHz: Int,
    val encoding: AudioEncodingOption,
    val channelMode: ChannelModeOption,
    val bufferSizeBytes: Int,
)

class HighQualityAudioRecorder(
    private val context: Context,
    private val repository: TimelineRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(LiveRecordingState())
    val state: StateFlow<LiveRecordingState> = _state.asStateFlow()

    @Volatile
    private var activeRecord: AudioRecord? = null
    private var writerJob: Job? = null
    private var activeFile: File? = null
    private var activeConfig: ResolvedAudioConfig? = null
    private var activeStartedAtMs: Long = 0L
    @Volatile
    private var totalBytesWritten: Long = 0L
    @Volatile
    private var aacFinalizedOk: Boolean = true
    private val collectedPeaks = mutableListOf<Float>()

    @SuppressLint("MissingPermission")
    suspend fun start(settings: AppSettings): Boolean = mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (_state.value.isRecording) return true
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.value = LiveRecordingState(lastError = "Microphone permission is not granted.")
            return false
        }

        val (record, resolved) = createBestAudioRecord(settings) ?: run {
            _state.value = LiveRecordingState(lastError = "Could not initialize AudioRecord with selected source.")
            return false
        }

        val chosenDevice = AudioDeviceInspector.resolvePreferredInputDevice(
            context = context,
            preferredInputDeviceId = settings.preferredInputDeviceId,
            preferExternal = settings.preferExternalMicrophone,
        )
        val appliedPreferred = if (chosenDevice != null) {
            runCatching { record.setPreferredDevice(chosenDevice) }.getOrDefault(false)
        } else {
            false
        }
        if (!appliedPreferred && settings.preferExternalMicrophone &&
            settings.preferredInputDeviceId != null &&
            chosenDevice?.id != settings.preferredInputDeviceId
        ) {
            AudioDeviceInspector.findInputDevice(context, settings.preferredInputDeviceId)?.let { fallbackDev ->
                try {
                    record.setPreferredDevice(fallbackDev)
                } catch (_: Exception) {
                    // Keep default routing if HAL rejects fallback device
                }
            }
        }

        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val stamp = FILE_STAMP_FORMAT.format(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()))
        val fileName = "snap_${stamp}_${id.take(6)}.${resolved.encoding.fileExtension}"
        val targetFile = repository.createRecordingFile(fileName)

        val chunkBytes = resolved.bufferSizeBytes.coerceIn(4096, 32768)
        val aacEncoder = if (resolved.encoding.isCompressedAac) {
            try {
                AacM4aStreamEncoder(
                    outputFile = targetFile,
                    sampleRateHz = resolved.sampleRateHz,
                    channelCount = resolved.channelMode.channelCount,
                    bitrateBps = resolved.encoding.aacBitrateBps,
                    maxInputBytes = chunkBytes,
                )
            } catch (e: Exception) {
                try { record.release() } catch (_: Exception) {}
                targetFile.delete()
                _state.value = LiveRecordingState(
                    lastError = "AAC encoder init failed: ${e.message ?: e.javaClass.simpleName}",
                )
                return false
            }
        } else {
            null
        }

        try {
            currentCoroutineContext().ensureActive()
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                try { aacEncoder?.close() } catch (_: Exception) {}
                targetFile.delete()
                record.release()
                _state.value = LiveRecordingState(
                    lastError = "Microphone capture blocked by system. Restart listener from app.",
                )
                return false
            }
        } catch (ce: CancellationException) {
            try { aacEncoder?.close() } catch (_: Exception) {}
            targetFile.delete()
            try { record.release() } catch (_: Exception) {}
            throw ce
        } catch (e: Exception) {
            try { aacEncoder?.close() } catch (_: Exception) {}
            targetFile.delete()
            try { record.release() } catch (_: Exception) {}
            _state.value = LiveRecordingState(lastError = "Recording failed: ${e.message ?: e.javaClass.simpleName}")
            return false
        }

        activeRecord = record
        activeFile = targetFile
        activeConfig = resolved
        activeStartedAtMs = now
        totalBytesWritten = 0L
        aacFinalizedOk = !resolved.encoding.isCompressedAac
        synchronized(collectedPeaks) { collectedPeaks.clear() }

        _state.value = LiveRecordingState(
            isRecording = true,
            startedAtEpochMs = now,
            elapsedMs = 0L,
            amplitude = 0f,
            activeSource = resolved.source,
            activeSampleRateHz = resolved.sampleRateHz,
            activeEncoding = resolved.encoding,
            activeChannelCount = resolved.channelMode.channelCount,
            lastError = null,
        )

        writerJob = scope.launch {
            captureLoop(record, targetFile, resolved, now, aacEncoder)
        }
        return true
    }

    suspend fun stopAndSave(): VoiceNote? = withContext(Dispatchers.IO + NonCancellable) {
        mutex.withLock {
            val record = activeRecord ?: return@withLock null
            val file = activeFile ?: return@withLock null
            val config = activeConfig ?: return@withLock null
            val job = writerJob
            val startedAt = activeStartedAtMs

            activeRecord = null
            activeFile = null
            activeConfig = null
            writerJob = null

            try { record.stop() } catch (_: Exception) {}
            job?.cancelAndJoin()
            try { record.release() } catch (_: Exception) {}

            val bytesWritten = totalBytesWritten
            val bytesPerSecond = config.sampleRateHz.toLong() *
                config.channelMode.channelCount.toLong() *
                (config.encoding.bitsPerSample / 8).toLong()
            val durationMs = if (bytesPerSecond > 0L) (bytesWritten * 1000L) / bytesPerSecond else 0L

            val peaksSnapshot = synchronized(collectedPeaks) { downsamplePeaks(collectedPeaks, TARGET_WAVEFORM_BARS) }

            _state.value = LiveRecordingState(isRecording = false)

            // Discard tiny accidental clicks under 150ms
            if (bytesWritten <= 0L || durationMs < MIN_VALID_RECORDING_MS) {
                file.delete()
                return@withLock null
            }

            if (config.encoding.isCompressedAac) {
                if (!aacFinalizedOk || !file.exists() || file.length() <= 0L) {
                    file.delete()
                    _state.value = LiveRecordingState(
                        isRecording = false,
                        lastError = "Failed to finalize AAC voice note.",
                    )
                    return@withLock null
                }
            } else {
                val finalized = runCatching {
                    WavHeaderWriter.finalizeHeader(
                        file = file,
                        sampleRateHz = config.sampleRateHz,
                        channels = config.channelMode.channelCount,
                        encoding = config.encoding,
                        dataSizeBytes = bytesWritten,
                    )
                    file.exists() && file.length() > 44L
                }.getOrDefault(false)
                if (!finalized) {
                    file.delete()
                    _state.value = LiveRecordingState(
                        isRecording = false,
                        lastError = "Failed to finalize WAV voice note.",
                    )
                    return@withLock null
                }
            }

            val finalFileSize = file.length()
            if (finalFileSize <= 0L) {
                file.delete()
                return@withLock null
            }

            val titleStamp = TITLE_STAMP_FORMAT.format(Instant.ofEpochMilli(startedAt).atZone(ZoneId.systemDefault()))
            val note = VoiceNote(
                id = UUID.randomUUID().toString(),
                title = "Voice Note · $titleStamp",
                fileName = file.name,
                createdAtEpochMs = startedAt,
                durationMs = durationMs,
                fileSizeBytes = finalFileSize,
                audioSource = config.source,
                sampleRateHz = config.sampleRateHz,
                channelCount = config.channelMode.channelCount,
                encoding = config.encoding,
                waveformPeaks = peaksSnapshot,
            )
            repository.addVoiceNote(note)
            note
        }
    }

    /**
     * Stops and saves any active recording on the recorder's own process-scoped coroutine scope
     * so service teardown (`onDestroy()`) cannot cancel finalization or orphan an open [AudioRecord].
     * Safe to invoke unconditionally (no-op when idle).
     */
    fun stopAndSaveAsync(onSaved: ((VoiceNote?) -> Unit)? = null) {
        if (!_state.value.isRecording && activeRecord == null) return
        scope.launch {
            val saved = stopAndSave()
            onSaved?.invoke(saved)
        }
    }

    private suspend fun abortFailedCapture(record: AudioRecord, errorMessage: String) {
        mutex.withLock {
            if (activeRecord !== record) return@withLock
            val file = activeFile
            activeRecord = null
            activeFile = null
            activeConfig = null
            writerJob = null
            try { record.stop() } catch (_: Exception) {}
            try { record.release() } catch (_: Exception) {}
            file?.delete()
            _state.value = LiveRecordingState(
                isRecording = false,
                lastError = errorMessage,
            )
        }
    }

    private fun captureLoop(
        record: AudioRecord,
        file: File,
        config: ResolvedAudioConfig,
        startedAtMs: Long,
        aacEncoder: AacM4aStreamEncoder?,
    ) {
        val prevPriority = try { Process.getThreadPriority(Process.myTid()) } catch (_: Exception) { null }
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Exception) {}

        try {
            val chunkBytes = config.bufferSizeBytes.coerceIn(4096, 32768)
            var bytesWritten = 0L

            if (config.encoding.isCompressedAac) {
                var encoder: AacM4aStreamEncoder? = aacEncoder
                var failureMessage: String? = null
                try {
                    val activeEncoder = encoder ?: AacM4aStreamEncoder(
                        outputFile = file,
                        sampleRateHz = config.sampleRateHz,
                        channelCount = config.channelMode.channelCount,
                        bitrateBps = config.encoding.aacBitrateBps,
                        maxInputBytes = chunkBytes,
                    ).also { encoder = it }
                    val frameBytes = config.channelMode.channelCount * 2
                    val byteBuf = ByteArray((chunkBytes / frameBytes) * frameBytes)
                    while (scope.isActive && activeRecord === record) {
                        val read = record.read(byteBuf, 0, byteBuf.size, AudioRecord.READ_BLOCKING)
                        if (read <= 0) {
                            if (activeRecord === record && scope.isActive) {
                                failureMessage = "Microphone interrupted by system (code $read)"
                            }
                            break
                        }
                        val aligned = (read / frameBytes) * frameBytes
                        if (aligned <= 0) continue
                        activeEncoder.encodePcm16(byteBuf, aligned)
                        bytesWritten += aligned.toLong()
                        totalBytesWritten = bytesWritten
                        val rms = compute16BitRms(byteBuf, aligned)
                        publishMeter(rms, startedAtMs)
                    }
                } catch (e: Exception) {
                    failureMessage = "AAC encode interrupted: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    aacFinalizedOk = encoder?.finish() == true
                    if (failureMessage != null && activeRecord === record) {
                        val msg = failureMessage
                        scope.launch { abortFailedCapture(record, msg) }
                    }
                }
                return
            }

            var failureMessage: String? = null
            try {
                BufferedOutputStream(FileOutputStream(file), 32 * 1024).use { out ->
                    WavHeaderWriter.writePlaceholderHeader(
                        out = out,
                        sampleRateHz = config.sampleRateHz,
                        channels = config.channelMode.channelCount,
                        encoding = config.encoding,
                    )

                    when (config.encoding) {
                        AudioEncodingOption.PCM_FLOAT_32 -> {
                            val floatCount = (chunkBytes / 4).coerceAtLeast(1024)
                            val floatBuf = FloatArray(floatCount)
                            val byteBuf = ByteBuffer.allocate(floatCount * 4).order(ByteOrder.LITTLE_ENDIAN)
                            while (scope.isActive && activeRecord === record) {
                                val read = record.read(floatBuf, 0, floatBuf.size, AudioRecord.READ_BLOCKING)
                                if (read <= 0) {
                                    if (activeRecord === record && scope.isActive) {
                                        failureMessage = "Microphone interrupted by system (code $read)"
                                    }
                                    break
                                }
                                byteBuf.clear()
                                var sumSq = 0.0
                                for (i in 0 until read) {
                                    val sample = floatBuf[i]
                                    byteBuf.putFloat(sample)
                                    sumSq += (sample * sample).toDouble()
                                }
                                out.write(byteBuf.array(), 0, read * 4)
                                bytesWritten += read * 4L
                                totalBytesWritten = bytesWritten
                                val rms = sqrt(sumSq / read).toFloat()
                                publishMeter(rms, startedAtMs)
                            }
                        }

                        AudioEncodingOption.PCM_24 -> {
                            val byteBuf = ByteArray((chunkBytes / 3) * 3)
                            while (scope.isActive && activeRecord === record) {
                                val read = record.read(byteBuf, 0, byteBuf.size, AudioRecord.READ_BLOCKING)
                                if (read <= 0) {
                                    if (activeRecord === record && scope.isActive) {
                                        failureMessage = "Microphone interrupted by system (code $read)"
                                    }
                                    break
                                }
                                val aligned = (read / 3) * 3
                                if (aligned <= 0) continue
                                out.write(byteBuf, 0, aligned)
                                bytesWritten += aligned.toLong()
                                totalBytesWritten = bytesWritten
                                val rms = compute24BitRms(byteBuf, aligned)
                                publishMeter(rms, startedAtMs)
                            }
                        }

                        else -> {
                            val byteBuf = ByteArray((chunkBytes / 2) * 2)
                            while (scope.isActive && activeRecord === record) {
                                val read = record.read(byteBuf, 0, byteBuf.size, AudioRecord.READ_BLOCKING)
                                if (read <= 0) {
                                    if (activeRecord === record && scope.isActive) {
                                        failureMessage = "Microphone interrupted by system (code $read)"
                                    }
                                    break
                                }
                                val aligned = (read / 2) * 2
                                if (aligned <= 0) continue
                                out.write(byteBuf, 0, aligned)
                                bytesWritten += aligned.toLong()
                                totalBytesWritten = bytesWritten
                                val rms = compute16BitRms(byteBuf, aligned)
                                publishMeter(rms, startedAtMs)
                            }
                        }
                    }
                    out.flush()
                }
            } catch (e: Exception) {
                failureMessage = "Write interrupted: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                if (failureMessage != null && activeRecord === record) {
                    val msg = failureMessage
                    scope.launch { abortFailedCapture(record, msg) }
                }
            }
        } finally {
            if (prevPriority != null) {
                try { Process.setThreadPriority(prevPriority) } catch (_: Exception) {}
            }
        }
    }

    private fun publishMeter(rms: Float, startedAtMs: Long) {
        // Gentle visual gain curve for voice levels
        val normalized = (rms * 3.5f).coerceIn(0f, 1f)
        synchronized(collectedPeaks) {
            if (collectedPeaks.size < MAX_RAW_PEAKS) {
                collectedPeaks.add(normalized)
            }
        }
        val current = _state.value
        if (current.isRecording) {
            _state.value = current.copy(
                elapsedMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
                amplitude = normalized,
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(settings: AppSettings): Pair<AudioRecord, ResolvedAudioConfig>? {
        // Hardware AAC-LC encoders typically cap at 48 kHz
        val requestedRate = if (settings.encoding.isCompressedAac && settings.sampleRate.hz > 48_000) {
            48_000
        } else {
            settings.sampleRate.hz
        }

        val candidates = buildList {
            // 1. Exact requested config
            add(Triple(settings.audioSource, requestedRate, settings.encoding) to settings.channelMode)
            // 2. If 96kHz rejected, fall back to 48kHz with same source/encoding/channels
            if (requestedRate != 48_000) {
                add(Triple(settings.audioSource, 48_000, settings.encoding) to settings.channelMode)
            }
            // 3. If 24-bit packed rejected by HAL, fall back to 32-bit float then 16-bit
            if (settings.encoding == AudioEncodingOption.PCM_24) {
                add(Triple(settings.audioSource, 48_000, AudioEncodingOption.PCM_FLOAT_32) to settings.channelMode)
            }
            add(Triple(settings.audioSource, 48_000, AudioEncodingOption.PCM_16) to settings.channelMode)
            // 4. If stereo rejected, fall back to mono
            if (settings.channelMode == ChannelModeOption.STEREO) {
                add(Triple(settings.audioSource, 48_000, settings.encoding) to ChannelModeOption.MONO)
                add(Triple(settings.audioSource, 48_000, AudioEncodingOption.PCM_16) to ChannelModeOption.MONO)
            }
            // 5. Final universal fallback
            add(Triple(AudioSourceOption.MIC, 48_000, AudioEncodingOption.PCM_16) to ChannelModeOption.MONO)
        }.distinct()

        for ((triple, channelMode) in candidates) {
            val (source, rate, encoding) = triple
            val minBuf = AudioRecord.getMinBufferSize(rate, channelMode.channelMask, encoding.audioFormat)
            if (minBuf <= 0) continue
            val bufferSize = maxOf(minBuf * 4, 8192)
            val record = runCatching {
                AudioRecord.Builder()
                    .setAudioSource(source.sourceId)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(encoding.audioFormat)
                            .setSampleRate(rate)
                            .setChannelMask(channelMode.channelMask)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .build()
            }.getOrNull() ?: continue

            if (record.state == AudioRecord.STATE_INITIALIZED) {
                return record to ResolvedAudioConfig(
                    source = source,
                    sampleRateHz = rate,
                    encoding = encoding,
                    channelMode = channelMode,
                    bufferSizeBytes = bufferSize,
                )
            }
            try { record.release() } catch (_: Exception) {}
        }
        return null
    }

    private fun compute16BitRms(buf: ByteArray, length: Int): Float {
        var sumSq = 0.0
        val samples = length / 2
        if (samples <= 0) return 0f
        var i = 0
        while (i + 1 < length) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toFloat() / 32768f
            sumSq += (sample * sample).toDouble()
            i += 2
        }
        return sqrt(sumSq / samples).toFloat()
    }

    private fun compute24BitRms(buf: ByteArray, length: Int): Float {
        var sumSq = 0.0
        val samples = length / 3
        if (samples <= 0) return 0f
        var i = 0
        while (i + 2 < length) {
            val b0 = buf[i].toInt() and 0xFF
            val b1 = buf[i + 1].toInt() and 0xFF
            val b2 = buf[i + 2].toInt() // sign-extended top byte
            val raw = (b2 shl 16) or (b1 shl 8) or b0
            val sample = raw.toFloat() / 8_388_608f
            sumSq += (sample * sample).toDouble()
            i += 3
        }
        return sqrt(sumSq / samples).toFloat()
    }

    private fun downsamplePeaks(raw: List<Float>, targetCount: Int): List<Float> {
        if (raw.isEmpty()) return emptyList()
        if (raw.size <= targetCount) return raw.toList()
        val result = ArrayList<Float>(targetCount)
        val step = raw.size.toFloat() / targetCount.toFloat()
        for (i in 0 until targetCount) {
            val start = (i * step).toInt()
            val end = min(((i + 1) * step).toInt().coerceAtLeast(start + 1), raw.size)
            var peak = 0f
            for (j in start until end) {
                val v = abs(raw[j])
                if (v > peak) peak = v
            }
            result.add(peak)
        }
        return result
    }

    companion object {
        private const val MIN_VALID_RECORDING_MS = 150L
        private const val TARGET_WAVEFORM_BARS = 48
        private const val MAX_RAW_PEAKS = 16_000
        private val FILE_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
        private val TITLE_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm")
    }
}
