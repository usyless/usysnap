package uk.usyless.usysnap.snapkey

import android.accessibilityservice.AccessibilityService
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

/**
 * Minimal Accessibility Service for:
 * 1. Invoking the native OPPO system screenshot via [GLOBAL_ACTION_TAKE_SCREENSHOT].
 * 2. Displaying the hardware-aligned recording animation pill next to the physical Snap Key
 *    using [android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] (zero extra permissions).
 *
 * Requests zero window content and no accessibility event subscriptions.
 */
class SnapScreenshotService : AccessibilityService() {

    private var serviceScope: CoroutineScope? = null
    private var recordingOverlay: SnapRecordingOverlay? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connectedFlow.value = true

        val overlay = SnapRecordingOverlay(this)
        recordingOverlay = overlay

        val app = application as? UsySnapApp ?: return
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
                    overlay.showOrUpdateRecording(
                        elapsedMs = recState.elapsedMs,
                        amplitude = recState.amplitude,
                        verticalOffsetDp = settings.popupVerticalOffsetDp,
                    )
                } else {
                    overlay.hideRecording()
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
        if (instance === this) {
            instance = null
        }
        _connectedFlow.value = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: SnapScreenshotService? = null

        private val _connectedFlow = MutableStateFlow(false)
        val connectedFlow: StateFlow<Boolean> = _connectedFlow.asStateFlow()

        val isConnected: Boolean
            get() = instance != null

        /**
         * Triggers the native Android / ColorOS screenshot pipeline (complete with OPPO's
         * native screenshot sound, animation, floating preview, and scroll-capture toolbar).
         */
        fun takeNativeScreenshot(): Boolean {
            val service = instance ?: return false
            return service.performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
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
