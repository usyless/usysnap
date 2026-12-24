package uk.usyless.usysnap

import android.app.Application
import uk.usyless.usysnap.audio.HighQualityAudioRecorder
import uk.usyless.usysnap.audio.WavAudioPlayer
import uk.usyless.usysnap.data.NoOpCapturePostProcessor
import uk.usyless.usysnap.data.ScreenshotProcessor
import uk.usyless.usysnap.data.SettingsRepository
import uk.usyless.usysnap.data.VoiceNoteProcessor
import uk.usyless.usysnap.data.VoiceNoteRepository
import uk.usyless.usysnap.snapkey.SnapKeyListenerService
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
