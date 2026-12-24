package uk.usyless.usysnap.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

data class InputDeviceDescriptor(
    val id: Int,
    val label: String,
    val detail: String,
    val deviceInfo: AudioDeviceInfo,
)

data class AudioHardwareCapabilities(
    val supportsUnprocessed: Boolean,
    val nativeSampleRateHz: Int,
    val inputDevices: List<InputDeviceDescriptor>,
)

object AudioDeviceInspector {

    fun inspect(context: Context): AudioHardwareCapabilities {
        val am = context.getSystemService(AudioManager::class.java)
        val supportsUnprocessed = am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
            ?.equals("true", ignoreCase = true) == true
        val nativeSampleRate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull() ?: 48_000

        val devices = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.filter { it.isSource }
            ?.map { info ->
                val typeName = friendlyTypeName(info.type)
                val address = info.address.takeIf { it.isNotBlank() && it != "0" }
                val rates = info.sampleRates
                    .takeIf { it.isNotEmpty() }
                    ?.maxOrNull()
                    ?.let { "up to ${it / 1000} kHz" }
                    ?: "adaptive rate"
                val channels = info.channelCounts
                    .takeIf { it.isNotEmpty() }
                    ?.maxOrNull()
                    ?.let { if (it > 1) "${it}ch" else "1ch" }
                    ?: ""
                val detail = listOfNotNull(
                    address?.let { "loc: $it" },
                    rates,
                    channels.takeIf { it.isNotEmpty() },
                ).joinToString(" · ")

                InputDeviceDescriptor(
                    id = info.id,
                    label = buildString {
                        append(typeName)
                        val prod = info.productName?.toString()?.trim()
                        if (!prod.isNullOrEmpty() && !prod.equals(android.os.Build.MODEL, ignoreCase = true)) {
                            append(" (").append(prod).append(")")
                        }
                    },
                    detail = detail,
                    deviceInfo = info,
                )
            }
            .orEmpty()

        return AudioHardwareCapabilities(
            supportsUnprocessed = supportsUnprocessed,
            nativeSampleRateHz = nativeSampleRate,
            inputDevices = devices,
        )
    }

    fun findInputDevice(context: Context, deviceId: Int?): AudioDeviceInfo? {
        if (deviceId == null) return null
        val am = context.getSystemService(AudioManager::class.java) ?: return null
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == deviceId }
    }

    private fun friendlyTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Microphone"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset Mic"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-C Microphone"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Headset (SCO)"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Audio Mic"
        AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony Input"
        else -> "Audio Input #$type"
    }
}
