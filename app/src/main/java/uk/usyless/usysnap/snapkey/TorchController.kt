package uk.usyless.usysnap.snapkey

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Zero-permission rear flashlight toggle using [CameraManager.setTorchMode].
 * Tracks live system torch state via [CameraManager.TorchCallback] so toggling stays
 * accurate even when the user also uses Quick Settings or lock-screen flashlight controls.
 */
class TorchController(context: Context) {

    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val rearFlashCameraId: String? = findRearFlashCameraId()

    private val _isTorchOn = MutableStateFlow(false)
    val isTorchOn: StateFlow<Boolean> = _isTorchOn.asStateFlow()

    private val callback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == rearFlashCameraId) {
                _isTorchOn.value = enabled
            }
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId == rearFlashCameraId) {
                _isTorchOn.value = false
            }
        }
    }

    fun register() {
        try {
            cameraManager?.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {}
    }

    fun unregister() {
        try {
            cameraManager?.unregisterTorchCallback(callback)
        } catch (_: Exception) {}
    }

    /**
     * Toggles the rear flashlight. Returns the new state (`true` = on, `false` = off),
     * or `null` if unavailable (e.g. camera currently in use).
     */
    fun toggle(): Boolean? {
        val cm = cameraManager ?: return null
        val id = rearFlashCameraId ?: return null
        val desired = !_isTorchOn.value
        return try {
            cm.setTorchMode(id, desired)
            _isTorchOn.value = desired
            desired
        } catch (_: Exception) {
            null
        }
    }

    private fun findRearFlashCameraId(): String? {
        val cm = cameraManager ?: return null
        return try {
            cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (_: Exception) {
            null
        }
    }
}
