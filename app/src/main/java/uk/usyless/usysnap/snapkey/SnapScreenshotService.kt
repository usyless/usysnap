package uk.usyless.usysnap.snapkey

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import uk.usyless.usysnap.UsySnapApp
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Minimal Accessibility Service for:
 * 1. Capturing full-resolution screen bitmaps via [takeScreenshot] (`canTakeScreenshot="true"`)
 *    for lossless PNG saving and the ColorOS-style floating preview.
 * 2. Rendering the floating screenshot preview and hardware-aligned Snap Key recording pill
 *    via [android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] (zero extra
 *    permissions — no `SYSTEM_ALERT_WINDOW` needed, works over the lock screen).
 *
 * Requests zero window content (`canRetrieveWindowContent="false"`) and zero accessibility
 * event subscriptions (`accessibilityEventTypes` unset -> `0.0%` idle CPU).
 */
class SnapScreenshotService : AccessibilityService() {

    private var serviceScope: CoroutineScope? = null
    private var recordingOverlay: SnapRecordingOverlay? = null
    private var screenshotPreviewOverlay: ScreenshotPreviewOverlay? = null
    private val screenshotExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "usysnap-screenshot").apply { isDaemon = true }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connectedFlow.value = true

        val recOverlay = SnapRecordingOverlay(this)
        recordingOverlay = recOverlay

        val previewOverlay = ScreenshotPreviewOverlay(this)
        screenshotPreviewOverlay = previewOverlay

        val app = application as? UsySnapApp ?: return
        app.container.screenshotWorkflowController.attachPreviewOverlay(
            overlay = previewOverlay,
            launcherContext = this,
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope

        scope.launch {
            combine(
                app.container.audioRecorder.state,
                app.container.settingsRepository.settingsFlow,
            ) { recState, settings ->
                recState to settings
            }.collect { (recState, settings) ->
                if (recState.isRecording && settings.recordingPopupEnabled) {
                    recOverlay.showOrUpdateRecording(
                        elapsedMs = recState.elapsedMs,
                        amplitude = recState.amplitude,
                        verticalOffsetDp = settings.popupVerticalOffsetDp,
                    )
                } else {
                    recOverlay.hideRecording()
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: accessibilityEventTypes is unset so this is never invoked.
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        serviceScope?.cancel()
        serviceScope = null
        recordingOverlay?.destroy()
        recordingOverlay = null
        screenshotPreviewOverlay?.dismissImmediately()
        screenshotPreviewOverlay = null
        (application as? UsySnapApp)?.container?.screenshotWorkflowController?.detachPreviewOverlay()
        if (instance === this) {
            instance = null
        }
        _connectedFlow.value = false
        screenshotExecutor.shutdown()
        super.onDestroy()
    }

    private fun captureDisplayInternal(
        onResult: (bitmap: Bitmap?, errorCode: Int?) -> Unit,
    ) {
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        var softwareBitmap: Bitmap? = null
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            if (hwBitmap != null) {
                                try {
                                    softwareBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                } finally {
                                    hwBitmap.recycle()
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed converting HardwareBuffer screenshot to Bitmap", e)
                        } finally {
                            try {
                                buffer.close()
                            } catch (_: Exception) {}
                        }
                        onResult(softwareBitmap, null)
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "AccessibilityService.takeScreenshot failed with errorCode=$errorCode")
                        onResult(null, errorCode)
                    }
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "takeScreenshot threw exception", e)
            onResult(null, ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
        }
    }

    companion object {
        private const val TAG = "SnapScreenshotService"

        @Volatile
        private var instance: SnapScreenshotService? = null

        private val _connectedFlow = MutableStateFlow(false)
        val connectedFlow: StateFlow<Boolean> = _connectedFlow.asStateFlow()

        val isConnected: Boolean
            get() = instance != null

        fun serviceContextOrNull(): Context? = instance

        /**
         * Captures a lossless full-resolution `ARGB_8888` screenshot bitmap of the default display.
         * Returns false immediately if the Accessibility Service is not connected.
         */
        fun captureLosslessScreenshot(
            onResult: (bitmap: Bitmap?, errorCode: Int?) -> Unit,
        ): Boolean {
            val service = instance ?: return false
            service.captureDisplayInternal(onResult)
            return true
        }

        /**
         * Shows a 3-second animated preview of the edge popup next to the physical Snap Key
         * so the user can check or fine-tune vertical alignment directly on their Find X9 Pro.
         */
        fun showOverlayPreview(verticalOffsetDp: Int): Boolean {
            val overlay = instance?.recordingOverlay ?: return false
            overlay.showPreview(verticalOffsetDp)
            return true
        }

        fun updateOverlayOffset(verticalOffsetDp: Int) {
            instance?.recordingOverlay?.updateOffsetWhileVisible(verticalOffsetDp)
        }
    }
}
