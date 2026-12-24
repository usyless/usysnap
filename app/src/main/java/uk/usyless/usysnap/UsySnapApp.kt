package uk.usyless.usysnap

import android.app.Application
import android.content.ComponentCallbacks2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import uk.usyless.usysnap.ai.AiWorkerClient
import uk.usyless.usysnap.ai.ModelStorageManager
import uk.usyless.usysnap.audio.HighQualityAudioRecorder
import uk.usyless.usysnap.audio.WavAudioPlayer
import uk.usyless.usysnap.data.NoOpCapturePostProcessor
import uk.usyless.usysnap.data.ScreenshotProcessor
import uk.usyless.usysnap.data.SettingsRepository
import uk.usyless.usysnap.data.TimelineDatabase
import uk.usyless.usysnap.data.TimelineRepository
import uk.usyless.usysnap.data.VoiceNoteProcessor
import uk.usyless.usysnap.snapkey.ScreenshotCaptureTracker
import uk.usyless.usysnap.snapkey.SnapKeyListenerService
import uk.usyless.usysnap.ui.ThumbnailLoader

/**
 * Main-process dependency container.
 *
 * Intentionally NEVER instantiates LiteRT-LM engines or loads `liblitertlm_jni.so` / OpenCL:
 * all native AI work runs inside the isolated `:ai` process via [aiWorkerClient], which exits
 * cleanly when idle so Android reclaims 100% of GPU and native heap memory.
 */
class AppContainer(application: Application) {
    val settingsRepository = SettingsRepository(application)
    val timelineDatabase = TimelineDatabase(application)
    val timelineRepository = TimelineRepository(application, timelineDatabase)
    val screenshotCaptureTracker = ScreenshotCaptureTracker(application, timelineRepository)

    val voiceNoteProcessor: VoiceNoteProcessor = NoOpCapturePostProcessor
    val screenshotProcessor: ScreenshotProcessor = NoOpCapturePostProcessor

    val audioRecorder = HighQualityAudioRecorder(application, timelineRepository)
    val audioPlayer = WavAudioPlayer()

    val modelStorageManager = ModelStorageManager(application)
    val aiWorkerClient = AiWorkerClient(application, timelineRepository)
}

class UsySnapApp : Application() {
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        // Keep the isolated :ai worker process lightweight — AiWorkerService manages its own deps.
        if (getProcessName().endsWith(":ai")) {
            return
        }
        container = AppContainer(this)
        SnapKeyListenerService.ensureChannels(this)
        appScope.launch {
            container.timelineRepository.load(recoverInterrupted = true)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!getProcessName().endsWith(":ai") && level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            ThumbnailLoader.clearAll()
        }
    }
}
