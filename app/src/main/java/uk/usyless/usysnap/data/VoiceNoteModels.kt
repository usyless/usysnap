package uk.usyless.usysnap.data

import android.media.AudioFormat
import android.media.MediaRecorder
import kotlinx.serialization.Serializable

@Serializable
enum class AudioSourceOption(
    val sourceId: Int,
    val label: String,
    val shortLabel: String,
    val description: String,
) {
    UNPROCESSED(
        sourceId = MediaRecorder.AudioSource.UNPROCESSED,
        label = "Unprocessed (Raw)",
        shortLabel = "RAW",
        description = "Raw mic signal without processing",
    ),
    CAMCORDER(
        sourceId = MediaRecorder.AudioSource.CAMCORDER,
        label = "Camcorder (Wideband)",
        shortLabel = "CAMCORDER",
        description = "Wideband video microphone path",
    ),
    VOICE_PERFORMANCE(
        sourceId = MediaRecorder.AudioSource.VOICE_PERFORMANCE,
        label = "Voice Performance",
        shortLabel = "VOCAL",
        description = "Low-latency close-mic vocal capture",
    ),
    VOICE_RECOGNITION(
        sourceId = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        label = "Voice Recognition",
        shortLabel = "SPEECH",
        description = "Tuned for speech and transcription",
    ),
    MIC(
        sourceId = MediaRecorder.AudioSource.MIC,
        label = "Standard Microphone",
        shortLabel = "MIC",
        description = "Primary microphone with system processing",
    ),
    DEFAULT(
        sourceId = MediaRecorder.AudioSource.DEFAULT,
        label = "System Default",
        shortLabel = "DEFAULT",
        description = "System default input",
    ),
}

@Serializable
enum class SampleRateOption(
    val hz: Int,
    val label: String,
    val detail: String,
) {
    HZ_48000(48_000, "48 kHz", "Native hardware rate"),
    HZ_96000(96_000, "96 kHz", "Hi-Res (falls back to 48 kHz if unsupported)"),
    HZ_44100(44_100, "44.1 kHz", "CD standard"),
    HZ_16000(16_000, "16 kHz", "Compact speech rate"),
}

@Serializable
enum class AudioEncodingOption(
    val audioFormat: Int,
    val bitsPerSample: Int,
    val wavFormatTag: Short,
    val fileExtension: String,
    val mimeType: String,
    val aacBitrateBps: Int,
    val label: String,
    val shortLabel: String,
    val detail: String,
) {
    AAC_256(
        audioFormat = AudioFormat.ENCODING_PCM_16BIT,
        bitsPerSample = 16,
        wavFormatTag = 0,
        fileExtension = "m4a",
        mimeType = "audio/mp4",
        aacBitrateBps = 256_000,
        label = "AAC 256 kbps (M4A)",
        shortLabel = "AAC 256k",
        detail = "High bitrate (~1.9 MB/min)",
    ),
    AAC_192(
        audioFormat = AudioFormat.ENCODING_PCM_16BIT,
        bitsPerSample = 16,
        wavFormatTag = 0,
        fileExtension = "m4a",
        mimeType = "audio/mp4",
        aacBitrateBps = 192_000,
        label = "AAC 192 kbps (M4A)",
        shortLabel = "AAC 192k",
        detail = "Balanced quality and size (~1.4 MB/min)",
    ),
    AAC_128(
        audioFormat = AudioFormat.ENCODING_PCM_16BIT,
        bitsPerSample = 16,
        wavFormatTag = 0,
        fileExtension = "m4a",
        mimeType = "audio/mp4",
        aacBitrateBps = 128_000,
        label = "AAC 128 kbps (M4A)",
        shortLabel = "AAC 128k",
        detail = "Compact voice notes (~0.95 MB/min)",
    ),
    PCM_FLOAT_32(
        audioFormat = AudioFormat.ENCODING_PCM_FLOAT,
        bitsPerSample = 32,
        wavFormatTag = 3, // IEEE Float
        fileExtension = "wav",
        mimeType = "audio/wav",
        aacBitrateBps = 0,
        label = "32-bit Float WAV",
        shortLabel = "32f WAV",
        detail = "Lossless 32-bit float",
    ),
    PCM_24(
        audioFormat = AudioFormat.ENCODING_PCM_24BIT_PACKED,
        bitsPerSample = 24,
        wavFormatTag = 1, // Linear PCM
        fileExtension = "wav",
        mimeType = "audio/wav",
        aacBitrateBps = 0,
        label = "24-bit PCM WAV",
        shortLabel = "24-bit WAV",
        detail = "Lossless 24-bit PCM",
    ),
    PCM_16(
        audioFormat = AudioFormat.ENCODING_PCM_16BIT,
        bitsPerSample = 16,
        wavFormatTag = 1, // Linear PCM
        fileExtension = "wav",
        mimeType = "audio/wav",
        aacBitrateBps = 0,
        label = "16-bit PCM WAV",
        shortLabel = "16-bit WAV",
        detail = "Lossless 16-bit PCM",
    );

    val isCompressedAac: Boolean
        get() = aacBitrateBps > 0
}

@Serializable
enum class ChannelModeOption(
    val channelMask: Int,
    val channelCount: Int,
    val label: String,
    val detail: String,
) {
    MONO(
        channelMask = AudioFormat.CHANNEL_IN_MONO,
        channelCount = 1,
        label = "Mono",
        detail = "Single channel, smaller files",
    ),
    STEREO(
        channelMask = AudioFormat.CHANNEL_IN_STEREO,
        channelCount = 2,
        label = "Stereo",
        detail = "Dual channel when supported",
    ),
}

@Serializable
enum class ProcessingStatus {
    NONE,
    QUEUED,
    PROCESSING,
    COMPLETED,
    FAILED,
}

@Serializable
data class VoiceNote(
    val id: String,
    val title: String,
    val fileName: String,
    val createdAtEpochMs: Long,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val audioSource: AudioSourceOption,
    val sampleRateHz: Int,
    val channelCount: Int,
    val encoding: AudioEncodingOption,
    val waveformPeaks: List<Float> = emptyList(),
    // Extensible fields designed for future transcription & AI summaries
    val transcript: String? = null,
    val summary: String? = null,
    val processingStatus: ProcessingStatus = ProcessingStatus.NONE,
    val tags: List<String> = emptyList(),
)

@Serializable
data class ScreenshotRecord(
    val id: String,
    val triggeredAtEpochMs: Long,
    val succeeded: Boolean,
    // Extensible fields designed for future screenshot OCR / analysis
    val extractedText: String? = null,
    val processingStatus: ProcessingStatus = ProcessingStatus.NONE,
)

data class AppSettings(
    val audioSource: AudioSourceOption = AudioSourceOption.UNPROCESSED,
    val sampleRate: SampleRateOption = SampleRateOption.HZ_48000,
    val encoding: AudioEncodingOption = AudioEncodingOption.PCM_FLOAT_32,
    val channelMode: ChannelModeOption = ChannelModeOption.MONO,
    val preferredInputDeviceId: Int? = null,
    val holdThresholdMs: Long = 280L,
    val multiPressWindowMs: Long = 300L,
    val hapticsEnabled: Boolean = true,
    val recordingPopupEnabled: Boolean = true,
    val popupVerticalOffsetDp: Int = 0,
    val alsoSaveTimelineScreenshotsToGallery: Boolean = false,
    val listenerDesired: Boolean = false,
    val nativeKeyOffConfirmed: Boolean = false,
    val batteryStepSkipped: Boolean = false,
    // On-device LiteRT-LM model configuration
    val gemmaModelPath: String? = null,
    val gemmaModelName: String? = null,
    val gemmaModelSignature: String? = null,
    val gemmaModelInfoJson: String? = null,
    val gemmaBackend: AcceleratorBackend = AcceleratorBackend.GPU,
    val embeddingModelPath: String? = null,
    val embeddingModelName: String? = null,
    val embeddingModelSignature: String? = null,
    val embeddingModelInfoJson: String? = null,
    val embeddingBackend: AcceleratorBackend = AcceleratorBackend.GPU,
    val transcriptionLanguage: String = "English",
    val deleteOriginalModelAfterImport: Boolean = false,
    // Unindexed reminder notification settings (default: every 4h between 12:00 and 00:00)
    val indexingReminderEnabled: Boolean = true,
    val indexingReminderIntervalHours: Int = 4,
    val indexingReminderStartHour: Int = 12,
    val indexingReminderEndHour: Int = 0,
)
