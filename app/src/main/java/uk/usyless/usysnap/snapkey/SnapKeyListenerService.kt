package uk.usyless.usysnap.snapkey

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import uk.usyless.usysnap.R
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.ScreenshotRecord
import uk.usyless.usysnap.ui.MainActivity
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID

data class ListenerStatus(
    val isRunning: Boolean = false,
    val hasMicForegroundCapability: Boolean = false,
    val isHandsFreeRecording: Boolean = false,
    val isTorchOn: Boolean = false,
    val lastEventMessage: String = "Idle",
)

/**
 * Foreground service dedicated exclusively to the OPPO Find X9 Pro Snap Key:
 * - Single press (screen on only, including lock screen): captures a lossless PNG screenshot via [SnapScreenshotService].
 * - Double press: toggles rear flashlight (zero extra permissions, works screen-off).
 * - Triple press: toggles hands-free high-quality recording (press once to stop & save).
 * - Press & hold: records while held and saves on release.
 */
class SnapKeyListenerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var logProcess: Process? = null
    private var readerThread: Thread? = null
    private var gestureController: SnapKeyGestureController? = null
    private var torchController: TorchController? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var isHandsFreeRecording = false

    @Volatile
    private var latestSettings: AppSettings = AppSettings()

    private val appContainer
        get() = (application as UsySnapApp).container

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)

        val torch = TorchController(this)
        torch.register()
        torchController = torch

        serviceScope.launch {
            torch.isTorchOn.collect { on ->
                _statusFlow.value = _statusFlow.value.copy(isTorchOn = on)
            }
        }
        serviceScope.launch {
            appContainer.settingsRepository.settingsFlow.collect { settings ->
                latestSettings = settings
            }
        }
        appContainer.screenshotWorkflowController.setStatusCallback { message ->
            _statusFlow.value = _statusFlow.value.copy(lastEventMessage = message)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequested = true
                gestureController?.cancelAll()
                val recordingActive = isHandsFreeRecording || appContainer.audioRecorder.state.value.isRecording
                isHandsFreeRecording = false
                if (recordingActive) {
                    serviceScope.launch {
                        try {
                            handleRecordingEnd()
                        } finally {
                            stopSelf()
                        }
                    }
                } else {
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_STOP_RECORDING -> {
                if (isHandsFreeRecording || appContainer.audioRecorder.state.value.isRecording) {
                    gestureController?.cancelAll()
                    serviceScope.launch { handleRecordingEnd() }
                } else {
                    gestureController?.forceStopHold()
                }
                return START_NOT_STICKY
            }
        }

        val hasMicPermission = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val serviceType = if (hasMicPermission) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }

        try {
            startForeground(
                NOTIFICATION_ID_ONGOING,
                buildOngoingNotification(
                    title = "UsySnap is listening",
                    text = "Tap: screenshot · 2×: torch · 3×/Hold: voice note",
                ),
                serviceType,
            )
        } catch (_: SecurityException) {
            startForeground(
                NOTIFICATION_ID_ONGOING,
                buildOngoingNotification(
                    title = "UsySnap is listening (screenshot & torch)",
                    text = "Open app to grant microphone recording capability",
                ),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        }

        if (checkSelfPermission(Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) {
            _statusFlow.value = ListenerStatus(
                isRunning = false,
                lastEventMessage = "Missing READ_LOGS permission",
            )
            stopSelf()
            return START_NOT_STICKY
        }

        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_RESUME)

        if (logProcess == null) {
            startLogListener(hasMicPermission)
        }

        return START_NOT_STICKY
    }

    private fun startLogListener(hasMicCap: Boolean) {
        stopRequested = false
        val startUptimeMs = SystemClock.uptimeMillis()

        val controller = SnapKeyGestureController(
            scope = serviceScope,
            holdThresholdMsProvider = { latestSettings.holdThresholdMs },
            multiPressWindowMsProvider = { latestSettings.multiPressWindowMs },
            minValidEventUptimeMs = (startUptimeMs - 150L).coerceAtLeast(0L),
            isHandsFreeRecordingProvider = { isHandsFreeRecording },
            onSinglePress = { handleSinglePress() },
            onDoublePress = { handleDoublePress() },
            onTriplePress = { handleTriplePress() },
            onHoldStart = { handleHoldStart() },
            onHoldEnd = { handleRecordingEnd() },
            onHandsFreeStop = { handleRecordingEnd() },
        )
        gestureController = controller

        try {
            val process = ProcessBuilder(SnapKeyLogParser.logcatCommand())
                .redirectErrorStream(true)
                .start()
            logProcess = process

            _statusFlow.value = _statusFlow.value.copy(
                isRunning = true,
                hasMicForegroundCapability = hasMicCap,
                lastEventMessage = "Listening for Snap Key",
            )

            val thread = Thread({
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val event = SnapKeyLogParser.parseLine(
                                line = line!!,
                                currentUptimeMs = SystemClock.uptimeMillis(),
                            ) ?: continue
                            controller.onEvent(event)
                        }
                    }
                } catch (_: Exception) {
                    // Process destroyed on stop
                } finally {
                    if (!stopRequested) {
                        showResumeNotification(this@SnapKeyListenerService)
                        stopSelf()
                    }
                }
            }, "usysnap-logcat")
            thread.isDaemon = true
            thread.start()
            readerThread = thread
        } catch (e: Exception) {
            _statusFlow.value = _statusFlow.value.copy(
                isRunning = false,
                lastEventMessage = "Log reader failed: ${e.message ?: e.javaClass.simpleName}",
            )
            showResumeNotification(this)
            stopSelf()
        }
    }

    private suspend fun handleSinglePress() {
        // Lock-screen screenshots are intentionally allowed; only ignore when the display is off.
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager?.isInteractive != true) {
            _statusFlow.value = _statusFlow.value.copy(
                lastEventMessage = "Ignored screenshot (screen off)",
            )
            return
        }

        val ok = appContainer.screenshotWorkflowController.triggerScreenshot()
        val now = System.currentTimeMillis()
        appContainer.screenshotProcessor.onScreenshotTriggered(
            ScreenshotRecord(
                id = UUID.randomUUID().toString(),
                triggeredAtEpochMs = now,
                succeeded = ok,
            ),
        )
        if (ok) {
            _statusFlow.value = _statusFlow.value.copy(
                lastEventMessage = "Capturing screenshot…",
            )
        } else {
            _statusFlow.value = _statusFlow.value.copy(
                lastEventMessage = "Screenshot failed — enable Accessibility Service",
            )
        }
    }

    private fun handleDoublePress() {
        val newState = torchController?.toggle()
        if (newState != null) {
            if (latestSettings.hapticsEnabled) {
                vibrateTick()
            }
            _statusFlow.value = _statusFlow.value.copy(
                isTorchOn = newState,
                lastEventMessage = if (newState) "Flashlight turned on" else "Flashlight turned off",
            )
        } else {
            _statusFlow.value = _statusFlow.value.copy(
                lastEventMessage = "Flashlight unavailable (camera in use)",
            )
        }
    }

    private suspend fun handleTriplePress() {
        if (isHandsFreeRecording) {
            handleRecordingEnd()
            return
        }
        val settings = appContainer.settingsRepository.current()
        if (settings.hapticsEnabled) {
            vibrateStart()
        }
        val started = appContainer.audioRecorder.start(settings)
        if (started) {
            isHandsFreeRecording = true
            _statusFlow.value = _statusFlow.value.copy(
                isHandsFreeRecording = true,
                lastEventMessage = "Hands-free recording (${settings.audioSource.shortLabel}) · press key to stop",
            )
        } else {
            val err = appContainer.audioRecorder.state.value.lastError ?: "Could not start recording"
            _statusFlow.value = _statusFlow.value.copy(lastEventMessage = err)
        }
    }

    private suspend fun handleHoldStart() {
        val settings = appContainer.settingsRepository.current()
        if (settings.hapticsEnabled) {
            vibrateStart()
        }
        val started = appContainer.audioRecorder.start(settings)
        if (started) {
            isHandsFreeRecording = false
            _statusFlow.value = _statusFlow.value.copy(
                isHandsFreeRecording = false,
                lastEventMessage = "Recording (${settings.audioSource.shortLabel} · ${settings.sampleRate.label})…",
            )
        } else {
            val err = appContainer.audioRecorder.state.value.lastError ?: "Could not start recording"
            _statusFlow.value = _statusFlow.value.copy(lastEventMessage = err)
        }
    }

    private suspend fun handleRecordingEnd() {
        isHandsFreeRecording = false
        val saved = appContainer.audioRecorder.stopAndSave()
        if (latestSettings.hapticsEnabled) {
            vibrateStop()
        }
        if (saved != null) {
            val secs = "%.1fs".format(saved.durationMs / 1000.0)
            _statusFlow.value = _statusFlow.value.copy(
                isHandsFreeRecording = false,
                lastEventMessage = "Saved voice note ($secs)",
            )
        } else {
            _statusFlow.value = _statusFlow.value.copy(
                isHandsFreeRecording = false,
                lastEventMessage = "Listening for Snap Key",
            )
        }
    }

    private fun vibrateTick() {
        try {
            val vm = getSystemService(VibratorManager::class.java) ?: return
            vm.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        } catch (_: Exception) {}
    }

    private fun vibrateStart() {
        try {
            val vm = getSystemService(VibratorManager::class.java) ?: return
            vm.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
        } catch (_: Exception) {}
    }

    private fun vibrateStop() {
        try {
            val vm = getSystemService(VibratorManager::class.java) ?: return
            vm.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK))
        } catch (_: Exception) {}
    }

    private fun buildOngoingNotification(
        title: String,
        text: String,
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return Notification.Builder(this, CHANNEL_LISTENER)
            .setSmallIcon(R.drawable.ic_stat_snap)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        stopRequested = true
        isHandsFreeRecording = false
        appContainer.screenshotWorkflowController.setStatusCallback(null)
        torchController?.unregister()
        torchController = null
        gestureController?.cancelAll()
        gestureController = null
        logProcess?.destroy()
        logProcess = null
        readerThread = null
        serviceScope.cancel()
        // Ensure any active recording (hands-free or hold) is cleanly stopped, saved, and
        // released on the recorder's own process-scoped coroutine scope so AudioRecord and
        // the floating edge pill are never orphaned if stopService() jumps straight to onDestroy().
        appContainer.audioRecorder.stopAndSaveAsync()
        _statusFlow.value = _statusFlow.value.copy(
            isRunning = false,
            hasMicForegroundCapability = false,
            isHandsFreeRecording = false,
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val ACTION_STOP = "uk.usyless.usysnap.action.STOP_LISTENER"
        private const val ACTION_STOP_RECORDING = "uk.usyless.usysnap.action.STOP_RECORDING"

        private const val CHANNEL_LISTENER = "usysnap_listener_quiet"
        private const val CHANNEL_RESUME = "usysnap_resume"

        private const val NOTIFICATION_ID_ONGOING = 1001
        private const val NOTIFICATION_ID_RESUME = 1002

        private val _statusFlow = MutableStateFlow(ListenerStatus())
        val statusFlow: StateFlow<ListenerStatus> = _statusFlow.asStateFlow()

        val isRunning: Boolean
            get() = _statusFlow.value.isRunning

        fun start(context: Context) {
            val intent = Intent(context, SnapKeyListenerService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            if (isRunning) {
                val stopIntent = Intent(context, SnapKeyListenerService::class.java).apply {
                    action = ACTION_STOP
                }
                try {
                    context.startService(stopIntent)
                    return
                } catch (_: Exception) {
                    // Fall back to stopService if background service start is restricted
                }
            }
            context.stopService(Intent(context, SnapKeyListenerService::class.java))
        }

        fun stopActiveRecording(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, SnapKeyListenerService::class.java).apply {
                action = ACTION_STOP_RECORDING
            }
            context.startService(intent)
        }

        fun ensureChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.deleteNotificationChannel("usysnap_recording_active")
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_LISTENER,
                    "Snap Key Listener",
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = "Ongoing foreground service notification. Safe to turn off in Android notification settings."
                    setShowBadge(false)
                },
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_RESUME,
                    "Resume Snap Key Listener",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Prompts to resume listening after a phone reboot or update."
                },
            )
            uk.usyless.usysnap.ai.AiWorkerService.ensureIndexingChannel(context)
            uk.usyless.usysnap.system.IndexingReminderScheduler.ensureChannel(context)
        }

        fun showResumeNotification(context: Context) {
            ensureChannels(context)
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val intent = Intent(context, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_START_LISTENER, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pi = PendingIntent.getActivity(
                context,
                2,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notif = Notification.Builder(context, CHANNEL_RESUME)
                .setSmallIcon(R.drawable.ic_stat_snap)
                .setContentTitle("Tap to resume UsySnap")
                .setContentText("Android requires foreground confirmation to re-attach the Snap Key listener.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID_RESUME, notif)
        }
    }
}
