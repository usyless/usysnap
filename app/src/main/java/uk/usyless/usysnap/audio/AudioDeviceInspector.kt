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

data class InputDeviceCandidate(
    val id: Int,
    val type: Int,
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
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.isSource && it.id == deviceId }
    }

    fun resolvePreferredInputDevice(
        context: Context,
        preferredInputDeviceId: Int?,
        preferExternal: Boolean,
    ): AudioDeviceInfo? {
        if (!preferExternal && preferredInputDeviceId == null) return null
        val am = context.getSystemService(AudioManager::class.java) ?: return null
        val sourceDevices = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource }
        val chosenId = selectPreferredInputDeviceId(
            devices = sourceDevices.map { InputDeviceCandidate(id = it.id, type = it.type) },
            preferredInputDeviceId = preferredInputDeviceId,
            preferExternal = preferExternal,
        ) ?: return null
        return sourceDevices.firstOrNull { it.id == chosenId }
    }

    internal fun externalInputPriority(type: Int): Int? = when (type) {
        AudioDeviceInfo.TYPE_USB_HEADSET -> 1
        AudioDeviceInfo.TYPE_USB_DEVICE -> 2
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> 3
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> 4
        AudioDeviceInfo.TYPE_LINE_ANALOG -> 5
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> 6
        AudioDeviceInfo.TYPE_AUX_LINE -> 7
        AudioDeviceInfo.TYPE_BLE_HEADSET -> 8
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 9
        else -> null
    }

    fun isExternalInputDeviceType(type: Int): Boolean = externalInputPriority(type) != null

    internal fun selectPreferredInputDeviceId(
        devices: List<InputDeviceCandidate>,
        preferredInputDeviceId: Int?,
        preferExternal: Boolean,
    ): Int? {
        val explicitDevice = preferredInputDeviceId?.let { id ->
            devices.firstOrNull { it.id == id }
        }
        if (preferExternal) {
            if (explicitDevice != null && isExternalInputDeviceType(explicitDevice.type)) {
                return explicitDevice.id
            }
            val bestExternal = devices
                .mapNotNull { candidate ->
                    externalInputPriority(candidate.type)?.let { priority -> candidate to priority }
                }
                .minByOrNull { it.second }
                ?.first
            if (bestExternal != null) {
                return bestExternal.id
            }
        }
        return explicitDevice?.id
    }

    private fun friendlyTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Microphone"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset Mic"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB-C Microphone"
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> "External Line Input"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Headset (SCO)"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Audio Mic"
        AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony Input"
        else -> "Audio Input #$type"
    }
}
