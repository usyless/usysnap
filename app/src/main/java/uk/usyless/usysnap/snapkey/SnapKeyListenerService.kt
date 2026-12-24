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
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import uk.usyless.usysnap.R
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.ScreenshotRecord
import uk.usyless.usysnap.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID

data class ListenerStatus(
    val isRunning: Boolean = false,
    val hasMicForegroundCapability: Boolean = false,
    val screenshotsTaken: Int = 0,
    val recordingsSaved: Int = 0,
    val lastEventMessage: String = "Idle",
)

/**
 * Foreground service dedicated exclusively to the OPPO Find X9 Pro Snap Key:
 * - Starts from the foreground with `specialUse | microphone` when RECORD_AUDIO is granted,
 *   granting valid Android 17 While-In-Use microphone capability without activating the green
 *   privacy indicator until the Snap Key is physically held.
 * - Spawns a strictly filtered `logcat` process (`--uid=1000 -e KEYCODE_ACTION_BUTTON_CLICK`)
 *   so this process sleeps at 0% CPU until the Snap Key is pressed.
 */
class SnapKeyListenerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var logProcess: Process? = null
    private var readerThread: Thread? = null
    private var gestureController: SnapKeyGestureController? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var latestSettings: AppSettings = AppSettings()

    private val appContainer
        get() = (application as UsySnapApp).container

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        serviceScope.launch {
            appContainer.settingsRepository.settingsFlow.collect { settings ->
                latestSettings = settings
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequested = true
                gestureController?.forceStopHold()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_RECORDING -> {
                gestureController?.forceStopHold()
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
                    text = "Tap: native screenshot · Hold: voice note",
                    isRecording = false,
                ),
                serviceType,
            )
        } catch (e: SecurityException) {
            // Fallback to specialUse only if microphone FGS start was rejected from background
            startForeground(
                NOTIFICATION_ID_ONGOING,
                buildOngoingNotification(
                    title = "UsySnap is listening (screenshot only)",
                    text = "Open app to grant microphone recording capability",
                    isRecording = false,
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

        // Cancel any lingering "Tap to resume" notification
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
            minValidEventUptimeMs = (startUptimeMs - 150L).coerceAtLeast(0L),
            onSinglePress = { handleSinglePress() },
            onHoldStart = { handleHoldStart() },
            onHoldEnd = { handleHoldEnd() },
        )
        gestureController = controller

        try {
            val process = ProcessBuilder(SnapKeyLogParser.logcatCommand())
                .redirectErrorStream(true)
                .start()
            logProcess = process

            _statusFlow.value = ListenerStatus(
                isRunning = true,
                hasMicForegroundCapability = hasMicCap,
                screenshotsTaken = _statusFlow.value.screenshotsTaken,
                recordingsSaved = _statusFlow.value.recordingsSaved,
                lastEventMessage = "Listening for Find X9 Pro Snap Key",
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
            _statusFlow.value = ListenerStatus(
                isRunning = false,
                lastEventMessage = "Log reader failed: ${e.message ?: e.javaClass.simpleName}",
            )
            showResumeNotification(this)
            stopSelf()
        }
    }

    private suspend fun handleSinglePress() {
        val ok = SnapScreenshotService.takeNativeScreenshot()
        val now = System.currentTimeMillis()
        appContainer.screenshotProcessor.onScreenshotTriggered(
            ScreenshotRecord(
                id = UUID.randomUUID().toString(),
                triggeredAtEpochMs = now,
                succeeded = ok,
            ),
        )
        if (ok) {
            val count = _statusFlow.value.screenshotsTaken + 1
            _statusFlow.value = _statusFlow.value.copy(
                screenshotsTaken = count,
                lastEventMessage = "Native OPPO screenshot triggered",
            )
            updateNotification(
                title = "UsySnap is listening",
                text = "Last action: screenshot ($count)",
                isRecording = false,
            )
        } else {
            _statusFlow.value = _statusFlow.value.copy(
                lastEventMessage = "Screenshot failed — enable Accessibility Service",
            )
            updateNotification(
                title = "Accessibility service needed",
                text = "Enable UsySnap Screenshot & Edge Pill in Accessibility settings",
                isRecording = false,
            )
        }
    }

    private suspend fun handleHoldStart() {
        val settings = appContainer.settingsRepository.current()
        if (settings.hapticsEnabled) {
            vibrateStart()
        }
        val started = appContainer.audioRecorder.start(settings)
        if (started) {
            _statusFlow.value = _statusFlow.value.copy(
                lastEventMessage = "Recording (${settings.audioSource.shortLabel} · ${settings.sampleRate.label})…",
            )
            updateNotification(
                title = "Recording voice note…",
                text = "Release Snap Key to save (${settings.audioSource.label})",
                isRecording = true,
            )
        } else {
            val err = appContainer.audioRecorder.state.value.lastError ?: "Could not start recording"
            _statusFlow.value = _statusFlow.value.copy(lastEventMessage = err)
            updateNotification(
                title = "Recording failed",
                text = err,
                isRecording = false,
            )
        }
    }

    private suspend fun handleHoldEnd() {
        val saved = appContainer.audioRecorder.stopAndSave()
        if (latestSettings.hapticsEnabled) {
            vibrateStop()
        }
        if (saved != null) {
            val count = _statusFlow.value.recordingsSaved + 1
            val secs = "%.1fs".format(saved.durationMs / 1000.0)
            _statusFlow.value = _statusFlow.value.copy(
                recordingsSaved = count,
                lastEventMessage = "Saved voice note ($secs)",
            )
            updateNotification(
                title = "UsySnap is listening",
                text = "Saved $secs voice note ($count total)",
                isRecording = false,
            )
        } else {
            _statusFlow.value = _statusFlow.value.copy(
                lastEventMessage = "Listening for Find X9 Pro Snap Key",
            )
            updateNotification(
                title = "UsySnap is listening",
                text = "Tap: native screenshot · Hold: voice note",
                isRecording = false,
            )
        }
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

    private fun updateNotification(title: String, text: String, isRecording: Boolean) {
        getSystemService(NotificationManager::class.java)?.notify(
            NOTIFICATION_ID_ONGOING,
            buildOngoingNotification(title, text, isRecording),
        )
    }

    private fun buildOngoingNotification(
        title: String,
        text: String,
        isRecording: Boolean,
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

        val channelId = if (isRecording) CHANNEL_RECORDING else CHANNEL_LISTENER
        val builder = Notification.Builder(this, channelId)
            .setSmallIcon(if (isRecording) R.drawable.ic_mic else R.drawable.ic_stat_snap)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentPi)
            .setOngoing(true)

        if (isRecording) {
            val stopRecIntent = Intent(this, SnapKeyListenerService::class.java).apply {
                action = ACTION_STOP_RECORDING
            }
            val stopRecPi = PendingIntent.getService(
                this,
                1,
                stopRecIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(null, "Stop & Save", stopRecPi).build(),
            )
        }

        return builder.build()
    }

    override fun onDestroy() {
        stopRequested = true
        gestureController?.cancelAll()
        gestureController = null
        logProcess?.destroy()
        logProcess = null
        readerThread = null
        serviceScope.cancel()
        _statusFlow.value = _statusFlow.value.copy(
            isRunning = false,
            hasMicForegroundCapability = false,
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val ACTION_STOP = "uk.usyless.usysnap.action.STOP_LISTENER"
        private const val ACTION_STOP_RECORDING = "uk.usyless.usysnap.action.STOP_RECORDING"

        private const val CHANNEL_LISTENER = "usysnap_listener_quiet"
        private const val CHANNEL_RECORDING = "usysnap_recording_active"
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
            context.stopService(Intent(context, SnapKeyListenerService::class.java))
        }

        fun ensureChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_LISTENER,
                    "Snap Key Listener",
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = "Silent status notification while UsySnap watches for Snap Key presses."
                    setShowBadge(false)
                },
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_RECORDING,
                    "Active Voice Recording",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Shown while holding the Snap Key to record a voice note."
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
