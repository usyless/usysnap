package uk.usyless.usysnap.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "usysnap_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val AUDIO_SOURCE = stringPreferencesKey("audio_source")
        val SAMPLE_RATE = stringPreferencesKey("sample_rate")
        val ENCODING = stringPreferencesKey("encoding")
        val CHANNEL_MODE = stringPreferencesKey("channel_mode")
        val PREFERRED_INPUT_DEVICE_ID = intPreferencesKey("preferred_input_device_id")
        val HOLD_THRESHOLD_MS = longPreferencesKey("hold_threshold_ms")
        val MULTI_PRESS_WINDOW_MS = longPreferencesKey("multi_press_window_ms")
        val HAPTICS_ENABLED = booleanPreferencesKey("haptics_enabled")
        val RECORDING_POPUP_ENABLED = booleanPreferencesKey("recording_popup_enabled")
        val POPUP_VERTICAL_OFFSET_DP = intPreferencesKey("popup_vertical_offset_dp")
        val LISTENER_DESIRED = booleanPreferencesKey("listener_desired")
        val NATIVE_KEY_OFF_CONFIRMED = booleanPreferencesKey("native_key_off_confirmed")
        val BATTERY_STEP_SKIPPED = booleanPreferencesKey("battery_step_skipped")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        AppSettings(
            audioSource = prefs[Keys.AUDIO_SOURCE]
                ?.let { runCatching { AudioSourceOption.valueOf(it) }.getOrNull() }
                ?: AudioSourceOption.UNPROCESSED,
            sampleRate = prefs[Keys.SAMPLE_RATE]
                ?.let { runCatching { SampleRateOption.valueOf(it) }.getOrNull() }
                ?: SampleRateOption.HZ_48000,
            encoding = prefs[Keys.ENCODING]
                ?.let { runCatching { AudioEncodingOption.valueOf(it) }.getOrNull() }
                ?: AudioEncodingOption.PCM_FLOAT_32,
            channelMode = prefs[Keys.CHANNEL_MODE]
                ?.let { runCatching { ChannelModeOption.valueOf(it) }.getOrNull() }
                ?: ChannelModeOption.MONO,
            preferredInputDeviceId = prefs[Keys.PREFERRED_INPUT_DEVICE_ID]?.takeIf { it >= 0 },
            holdThresholdMs = (prefs[Keys.HOLD_THRESHOLD_MS] ?: 280L).coerceIn(150L, 600L),
            multiPressWindowMs = (prefs[Keys.MULTI_PRESS_WINDOW_MS] ?: 300L).coerceIn(200L, 450L),
            hapticsEnabled = prefs[Keys.HAPTICS_ENABLED] ?: true,
            recordingPopupEnabled = prefs[Keys.RECORDING_POPUP_ENABLED] ?: true,
            popupVerticalOffsetDp = (prefs[Keys.POPUP_VERTICAL_OFFSET_DP] ?: 0).coerceIn(-48, 48),
            listenerDesired = prefs[Keys.LISTENER_DESIRED] ?: false,
            nativeKeyOffConfirmed = prefs[Keys.NATIVE_KEY_OFF_CONFIRMED] ?: false,
            batteryStepSkipped = prefs[Keys.BATTERY_STEP_SKIPPED] ?: false,
        )
    }

    suspend fun current(): AppSettings = settingsFlow.first()

    suspend fun setAudioSource(source: AudioSourceOption) {
        context.settingsDataStore.edit { it[Keys.AUDIO_SOURCE] = source.name }
    }

    suspend fun setSampleRate(rate: SampleRateOption) {
        context.settingsDataStore.edit { it[Keys.SAMPLE_RATE] = rate.name }
    }

    suspend fun setEncoding(encoding: AudioEncodingOption) {
        context.settingsDataStore.edit { it[Keys.ENCODING] = encoding.name }
    }

    suspend fun setChannelMode(mode: ChannelModeOption) {
        context.settingsDataStore.edit { it[Keys.CHANNEL_MODE] = mode.name }
    }

    suspend fun setPreferredInputDeviceId(deviceId: Int?) {
        context.settingsDataStore.edit {
            if (deviceId == null) {
                it.remove(Keys.PREFERRED_INPUT_DEVICE_ID)
            } else {
                it[Keys.PREFERRED_INPUT_DEVICE_ID] = deviceId
            }
        }
    }

    suspend fun setHoldThresholdMs(ms: Long) {
        context.settingsDataStore.edit { it[Keys.HOLD_THRESHOLD_MS] = ms.coerceIn(150L, 600L) }
    }

    suspend fun setMultiPressWindowMs(ms: Long) {
        context.settingsDataStore.edit { it[Keys.MULTI_PRESS_WINDOW_MS] = ms.coerceIn(200L, 450L) }
    }

    suspend fun setHapticsEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.HAPTICS_ENABLED] = enabled }
    }

    suspend fun setRecordingPopupEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.RECORDING_POPUP_ENABLED] = enabled }
    }

    suspend fun setPopupVerticalOffsetDp(offsetDp: Int) {
        context.settingsDataStore.edit { it[Keys.POPUP_VERTICAL_OFFSET_DP] = offsetDp.coerceIn(-48, 48) }
    }

    suspend fun setListenerDesired(desired: Boolean) {
        context.settingsDataStore.edit { it[Keys.LISTENER_DESIRED] = desired }
    }

    suspend fun setNativeKeyOffConfirmed(confirmed: Boolean) {
        context.settingsDataStore.edit { it[Keys.NATIVE_KEY_OFF_CONFIRMED] = confirmed }
    }

    suspend fun setBatteryStepSkipped(skipped: Boolean) {
        context.settingsDataStore.edit { it[Keys.BATTERY_STEP_SKIPPED] = skipped }
    }
}
