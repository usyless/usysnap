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
        description = "Direct raw microphone signal without AGC, noise suppression, or voice-band filtering. Best fidelity when supported.",
    ),
    CAMCORDER(
        sourceId = MediaRecorder.AudioSource.CAMCORDER,
        label = "Camcorder (Wideband)",
        shortLabel = "CAMCORDER",
        description = "Video-capture microphone path. Often engages OPPO's higher-SNR wide-frequency mics with richer audio.",
    ),
    VOICE_PERFORMANCE(
        sourceId = MediaRecorder.AudioSource.VOICE_PERFORMANCE,
        label = "Voice Performance",
        shortLabel = "VOCAL",
        description = "Low-latency vocal capture path tuned for natural singing and close-mic clarity.",
    ),
    VOICE_RECOGNITION(
        sourceId = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        label = "Voice Recognition",
        shortLabel = "SPEECH",
        description = "Speech-optimized input with reduced aggressive gain pumping; great for future transcription.",
    ),
    MIC(
        sourceId = MediaRecorder.AudioSource.MIC,
        label = "Standard Microphone",
        shortLabel = "MIC",
        description = "Default primary microphone with system speech processing enabled.",
    ),
    DEFAULT(
        sourceId = MediaRecorder.AudioSource.DEFAULT,
        label = "System Default",
        shortLabel = "DEFAULT",
        description = "Standard Android fallback input source.",
    ),
}

@Serializable
enum class SampleRateOption(
    val hz: Int,
    val label: String,
    val detail: String,
) {
    HZ_48000(48_000, "48 kHz", "Native Android hardware rate (zero resampling)"),
    HZ_96000(96_000, "96 kHz", "Hi-Res capture (falls back to 48 kHz if unsupported)"),
    HZ_44100(44_100, "44.1 kHz", "CD-standard sample rate"),
    HZ_16000(16_000, "16 kHz", "Compact speech rate (native for Whisper/ASR)"),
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
        detail = "Transparent studio-grade compressed audio (~1.9 MB/min), universal playback",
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
        detail = "High-quality compressed audio (~1.4 MB/min), great quality/size balance",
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
        detail = "Compact crisp voice notes (~0.95 MB/min)",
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
        detail = "Lossless, maximum dynamic range & zero digital clipping",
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
        detail = "Lossless high-resolution studio integer PCM",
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
        detail = "Lossless uncompressed WAV compatible with all players",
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
        detail = "Focused voice capture, half the file size",
    ),
    STEREO(
        channelMask = AudioFormat.CHANNEL_IN_STEREO,
        channelCount = 2,
        label = "Stereo",
        detail = "Captures multi-microphone spatial audio when supported",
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
    val gemmaBackend: AcceleratorBackend = AcceleratorBackend.GPU,
    val embeddingModelPath: String? = null,
    val embeddingModelName: String? = null,
    val embeddingModelSignature: String? = null,
    val embeddingBackend: AcceleratorBackend = AcceleratorBackend.GPU,
    val transcriptionLanguage: String = "English",
    val deleteOriginalModelAfterImport: Boolean = false,
    // Unindexed reminder notification settings (default: every 4h between 12:00 and 00:00)
    val indexingReminderEnabled: Boolean = true,
    val indexingReminderIntervalHours: Int = 4,
    val indexingReminderStartHour: Int = 12,
    val indexingReminderEndHour: Int = 0,
)
