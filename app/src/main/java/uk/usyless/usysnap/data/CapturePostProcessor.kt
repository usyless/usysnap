package uk.usyless.usysnap.data

import java.io.File

/**
 * Extension point for future on-device or cloud processing pipelines
 * (e.g., speech-to-text transcription, summarization, or screenshot OCR).
 */
interface VoiceNoteProcessor {
    suspend fun onVoiceNoteSaved(note: VoiceNote, audioFile: File)
}

/**
 * Extension point for future screenshot post-processing
 * (e.g., OCR indexing or tagging triggered after a Snap Key screenshot).
 */
interface ScreenshotProcessor {
    suspend fun onScreenshotTriggered(record: ScreenshotRecord)
}

object NoOpCapturePostProcessor : VoiceNoteProcessor, ScreenshotProcessor {
    override suspend fun onVoiceNoteSaved(note: VoiceNote, audioFile: File) = Unit
    override suspend fun onScreenshotTriggered(record: ScreenshotRecord) = Unit
}
