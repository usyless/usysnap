package uk.usyless.usysnap

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import uk.usyless.usysnap.ai.AiWorkerClient
import uk.usyless.usysnap.ai.ModelStorageManager
import uk.usyless.usysnap.audio.HighQualityAudioRecorder
import uk.usyless.usysnap.audio.WavAudioPlayer
import uk.usyless.usysnap.data.DataBackupManager
import uk.usyless.usysnap.data.SettingsRepository
import uk.usyless.usysnap.data.TimelineDatabase
import uk.usyless.usysnap.data.TimelineRepository
import uk.usyless.usysnap.data.countUnindexedItems
import uk.usyless.usysnap.snapkey.ScreenshotWorkflowController
import uk.usyless.usysnap.snapkey.SnapKeyListenerService
import uk.usyless.usysnap.system.IndexingReminderScheduler
import uk.usyless.usysnap.ui.MindSpaceCoordinator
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
    val screenshotWorkflowController = ScreenshotWorkflowController(
        context = application,
        timelineRepository = timelineRepository,
        settingsRepository = settingsRepository,
    )

    val audioRecorder = HighQualityAudioRecorder(application, timelineRepository)
    val audioPlayer = WavAudioPlayer()

    val modelStorageManager = ModelStorageManager(application)
    val aiWorkerClient = AiWorkerClient(application, timelineRepository)
    val dataBackupManager = DataBackupManager(application, timelineRepository, settingsRepository)

    val mindSpaceCoordinator = MindSpaceCoordinator(
        app = application,
        settingsRepository = settingsRepository,
        timelineRepository = timelineRepository,
        audioPlayer = audioPlayer,
        aiWorkerClient = aiWorkerClient,
    )
}

class UsySnapApp : Application() {
    lateinit var container: AppContainer
        private set

    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startedActivityCount = 0

    override fun onCreate() {
        super.onCreate()
        // Keep the isolated :ai worker process lightweight — AiWorkerService manages its own deps.
        if (getProcessName().endsWith(":ai")) {
            return
        }
        container = AppContainer(this)
        SnapKeyListenerService.ensureChannels(this)

        // Track process-wide foreground state across MainActivity, MindChatActivity, and SavedChatsActivity
        // so moving between in-app activities keeps warm models alive while true backgrounding reclaims 100% RAM.
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedActivityCount += 1
                    if (startedActivityCount == 1) {
                        container.aiWorkerClient.notifyAppForegrounded()
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                    if (startedActivityCount == 0 && !activity.isChangingConfigurations) {
                        ThumbnailLoader.clearAll()
                        container.aiWorkerClient.notifyAppBackgrounded()
                    }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )

        appScope.launch {
            val aiRunning = container.aiWorkerClient.isAiProcessRunning()
            // Avoid resetting actively-indexing PROCESSING rows if `:ai` survived a main-process restart
            container.timelineRepository.load(recoverInterrupted = !aiRunning)
            if (aiRunning) {
                container.aiWorkerClient.reattachIfWorkerRunning()
            }
            var lastReminderKey: List<Int>? = null
            combine(
                container.timelineRepository.items,
                container.settingsRepository.settingsFlow,
            ) { items, settings ->
                val unindexed = countUnindexedItems(items, settings)
                val key = listOf(
                    if (settings.indexingReminderEnabled) 1 else 0,
                    settings.indexingReminderIntervalHours,
                    settings.indexingReminderStartHour,
                    settings.indexingReminderEndHour,
                    if (IndexingReminderScheduler.hasConfiguredModel(settings)) 1 else 0,
                )
                Triple(settings, unindexed, key)
            }.distinctUntilChanged { a, b ->
                a.second == b.second && a.third == b.third
            }.collect { (settings, unindexed, key) ->
                val settingsChanged = lastReminderKey != null && lastReminderKey != key
                lastReminderKey = key
                IndexingReminderScheduler.syncSchedule(
                    context = this@UsySnapApp,
                    settings = settings,
                    unindexedCount = unindexed,
                    forceReschedule = settingsChanged,
                )
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!getProcessName().endsWith(":ai") && level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            ThumbnailLoader.clearAll()
        }
    }
}
