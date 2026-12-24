package dev.usy.usysnap.snapkey

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Minimal Accessibility Service strictly for invoking the native OPPO system screenshot
 * via [GLOBAL_ACTION_TAKE_SCREENSHOT]. Requests zero window content and no event subscriptions.
 */
class SnapScreenshotService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connectedFlow.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: accessibilityEventTypes is unset so this is never invoked.
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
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
    }
}
