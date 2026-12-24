package dev.usy.usysnap

import android.app.Application
import dev.usy.usysnap.audio.HighQualityAudioRecorder
import dev.usy.usysnap.audio.WavAudioPlayer
import dev.usy.usysnap.data.NoOpCapturePostProcessor
import dev.usy.usysnap.data.ScreenshotProcessor
import dev.usy.usysnap.data.SettingsRepository
import dev.usy.usysnap.data.VoiceNoteProcessor
import dev.usy.usysnap.data.VoiceNoteRepository
import dev.usy.usysnap.snapkey.SnapKeyListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AppContainer(application: Application) {
    val settingsRepository = SettingsRepository(application)
    val voiceNoteProcessor: VoiceNoteProcessor = NoOpCapturePostProcessor
    val screenshotProcessor: ScreenshotProcessor = NoOpCapturePostProcessor
    val voiceNoteRepository = VoiceNoteRepository(application, voiceNoteProcessor)
    val audioRecorder = HighQualityAudioRecorder(application, voiceNoteRepository)
    val audioPlayer = WavAudioPlayer()
}

class UsySnapApp : Application() {
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        SnapKeyListenerService.ensureChannels(this)
        appScope.launch {
            container.voiceNoteRepository.load()
        }
    }
}
