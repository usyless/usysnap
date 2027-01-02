package uk.usyless.usysnap.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import uk.usyless.usysnap.ai.ModelStorageManager
import java.io.File

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "usysnap_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val AUDIO_SOURCE = stringPreferencesKey("audio_source")
        val SAMPLE_RATE = stringPreferencesKey("sample_rate")
        val ENCODING = stringPreferencesKey("encoding")
        val CHANNEL_MODE = stringPreferencesKey("channel_mode")
        val PREFERRED_INPUT_DEVICE_ID = intPreferencesKey("preferred_input_device_id")
        val PREFER_EXTERNAL_MICROPHONE = booleanPreferencesKey("prefer_external_microphone")
        val HOLD_THRESHOLD_MS = longPreferencesKey("hold_threshold_ms")
        val MULTI_PRESS_WINDOW_MS = longPreferencesKey("multi_press_window_ms")
        val HAPTICS_ENABLED = booleanPreferencesKey("haptics_enabled")
        val RECORDING_POPUP_ENABLED = booleanPreferencesKey("recording_popup_enabled")
        val POPUP_VERTICAL_OFFSET_DP = intPreferencesKey("popup_vertical_offset_dp")
        val ALSO_SAVE_TIMELINE_SCREENSHOTS_TO_GALLERY = booleanPreferencesKey("also_save_timeline_screenshots_to_gallery")
        val LISTENER_DESIRED = booleanPreferencesKey("listener_desired")
        val NATIVE_KEY_OFF_CONFIRMED = booleanPreferencesKey("native_key_off_confirmed")
        val BATTERY_STEP_SKIPPED = booleanPreferencesKey("battery_step_skipped")
        val GEMMA_MODEL_PATH = stringPreferencesKey("gemma_model_path")
        val GEMMA_MODEL_NAME = stringPreferencesKey("gemma_model_name")
        val GEMMA_MODEL_SIGNATURE = stringPreferencesKey("gemma_model_signature")
        val GEMMA_MODEL_INFO_JSON = stringPreferencesKey("gemma_model_info_json")
        val GEMMA_BACKEND = stringPreferencesKey("gemma_backend")
        val EMBEDDING_MODEL_PATH = stringPreferencesKey("embedding_model_path")
        val EMBEDDING_MODEL_NAME = stringPreferencesKey("embedding_model_name")
        val EMBEDDING_MODEL_SIGNATURE = stringPreferencesKey("embedding_model_signature")
        val EMBEDDING_MODEL_INFO_JSON = stringPreferencesKey("embedding_model_info_json")
        val EMBEDDING_BACKEND = stringPreferencesKey("embedding_backend")
        val PARAKEET_MODEL_PATH = stringPreferencesKey("parakeet_model_path")
        val PARAKEET_MODEL_NAME = stringPreferencesKey("parakeet_model_name")
        val PARAKEET_MODEL_SIGNATURE = stringPreferencesKey("parakeet_model_signature")
        val PARAKEET_MODEL_INFO_JSON = stringPreferencesKey("parakeet_model_info_json")
        val PARAKEET_BACKEND = stringPreferencesKey("parakeet_backend")
        val TRANSCRIPTION_LANGUAGE = stringPreferencesKey("transcription_language")
        val DELETE_ORIGINAL_MODEL_AFTER_IMPORT = booleanPreferencesKey("delete_original_model_after_import")
        val INDEXING_REMINDER_ENABLED = booleanPreferencesKey("indexing_reminder_enabled")
        val INDEXING_REMINDER_INTERVAL_HOURS = intPreferencesKey("indexing_reminder_interval_hours")
        val INDEXING_REMINDER_START_HOUR = intPreferencesKey("indexing_reminder_start_hour")
        val INDEXING_REMINDER_END_HOUR = intPreferencesKey("indexing_reminder_end_hour")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        AppSettings(
            audioSource = prefs[Keys.AUDIO_SOURCE]
                ?.let { runCatching { AudioSourceOption.valueOf(it) }.getOrNull() }
                ?: AudioSourceOption.VOICE_RECOGNITION,
            sampleRate = prefs[Keys.SAMPLE_RATE]
                ?.let { runCatching { SampleRateOption.valueOf(it) }.getOrNull() }
                ?: SampleRateOption.HZ_48000,
            encoding = prefs[Keys.ENCODING]
                ?.let { runCatching { AudioEncodingOption.valueOf(it) }.getOrNull() }
                ?: AudioEncodingOption.AAC_256,
            channelMode = prefs[Keys.CHANNEL_MODE]
                ?.let { runCatching { ChannelModeOption.valueOf(it) }.getOrNull() }
                ?: ChannelModeOption.MONO,
            preferredInputDeviceId = prefs[Keys.PREFERRED_INPUT_DEVICE_ID]?.takeIf { it >= 0 },
            preferExternalMicrophone = prefs[Keys.PREFER_EXTERNAL_MICROPHONE] ?: false,
            holdThresholdMs = (prefs[Keys.HOLD_THRESHOLD_MS] ?: 280L).coerceIn(150L, 600L),
            multiPressWindowMs = (prefs[Keys.MULTI_PRESS_WINDOW_MS] ?: 300L).coerceIn(200L, 450L),
            hapticsEnabled = prefs[Keys.HAPTICS_ENABLED] ?: true,
            recordingPopupEnabled = prefs[Keys.RECORDING_POPUP_ENABLED] ?: true,
            popupVerticalOffsetDp = (prefs[Keys.POPUP_VERTICAL_OFFSET_DP] ?: 0).coerceIn(-48, 48),
            alsoSaveTimelineScreenshotsToGallery = prefs[Keys.ALSO_SAVE_TIMELINE_SCREENSHOTS_TO_GALLERY] ?: false,
            listenerDesired = prefs[Keys.LISTENER_DESIRED] ?: false,
            nativeKeyOffConfirmed = prefs[Keys.NATIVE_KEY_OFF_CONFIRMED] ?: false,
            batteryStepSkipped = prefs[Keys.BATTERY_STEP_SKIPPED] ?: false,
            gemmaModelPath = prefs[Keys.GEMMA_MODEL_PATH],
            gemmaModelName = prefs[Keys.GEMMA_MODEL_NAME],
            gemmaModelSignature = prefs[Keys.GEMMA_MODEL_SIGNATURE],
            gemmaModelInfoJson = prefs[Keys.GEMMA_MODEL_INFO_JSON],
            gemmaBackend = prefs[Keys.GEMMA_BACKEND]
                ?.let { runCatching { AcceleratorBackend.valueOf(it) }.getOrNull() }
                ?: AcceleratorBackend.GPU,
            embeddingModelPath = prefs[Keys.EMBEDDING_MODEL_PATH],
            embeddingModelName = prefs[Keys.EMBEDDING_MODEL_NAME],
            embeddingModelSignature = prefs[Keys.EMBEDDING_MODEL_SIGNATURE],
            embeddingModelInfoJson = prefs[Keys.EMBEDDING_MODEL_INFO_JSON],
            embeddingBackend = prefs[Keys.EMBEDDING_BACKEND]
                ?.let { runCatching { AcceleratorBackend.valueOf(it) }.getOrNull() }
                ?: if (ModelStorageManager.prefersNpuBackend(
                        prefs[Keys.EMBEDDING_MODEL_NAME] ?: prefs[Keys.EMBEDDING_MODEL_PATH],
                    )
                ) {
                    AcceleratorBackend.NPU
                } else {
                    AcceleratorBackend.GPU
                },
            parakeetModelPath = prefs[Keys.PARAKEET_MODEL_PATH],
            parakeetModelName = prefs[Keys.PARAKEET_MODEL_NAME],
            parakeetModelSignature = prefs[Keys.PARAKEET_MODEL_SIGNATURE],
            parakeetModelInfoJson = prefs[Keys.PARAKEET_MODEL_INFO_JSON],
            parakeetBackend = prefs[Keys.PARAKEET_BACKEND]
                ?.let { runCatching { AcceleratorBackend.valueOf(it) }.getOrNull() }
                ?: AcceleratorBackend.NPU,
            transcriptionLanguage = prefs[Keys.TRANSCRIPTION_LANGUAGE]?.takeIf { it.isNotBlank() } ?: "English",
            deleteOriginalModelAfterImport = prefs[Keys.DELETE_ORIGINAL_MODEL_AFTER_IMPORT] ?: false,
            indexingReminderEnabled = prefs[Keys.INDEXING_REMINDER_ENABLED] ?: true,
            indexingReminderIntervalHours = (prefs[Keys.INDEXING_REMINDER_INTERVAL_HOURS] ?: 4).coerceIn(1, 24),
            indexingReminderStartHour = (prefs[Keys.INDEXING_REMINDER_START_HOUR] ?: 12).coerceIn(0, 23),
            indexingReminderEndHour = (prefs[Keys.INDEXING_REMINDER_END_HOUR] ?: 0).coerceIn(0, 23),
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

    suspend fun setPreferExternalMicrophone(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.PREFER_EXTERNAL_MICROPHONE] = enabled }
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

    suspend fun setAlsoSaveTimelineScreenshotsToGallery(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.ALSO_SAVE_TIMELINE_SCREENSHOTS_TO_GALLERY] = enabled }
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

    suspend fun setGemmaModel(
        path: String?,
        name: String?,
        signature: String?,
        infoJson: String? = null,
    ) {
        context.settingsDataStore.edit { prefs ->
            if (path == null) {
                prefs.remove(Keys.GEMMA_MODEL_PATH)
                prefs.remove(Keys.GEMMA_MODEL_NAME)
                prefs.remove(Keys.GEMMA_MODEL_SIGNATURE)
                prefs.remove(Keys.GEMMA_MODEL_INFO_JSON)
            } else {
                prefs[Keys.GEMMA_MODEL_PATH] = path
                prefs[Keys.GEMMA_MODEL_NAME] = name ?: path.substringAfterLast('/')
                prefs[Keys.GEMMA_MODEL_SIGNATURE] = signature.orEmpty()
                if (infoJson != null) {
                    prefs[Keys.GEMMA_MODEL_INFO_JSON] = infoJson
                } else {
                    prefs.remove(Keys.GEMMA_MODEL_INFO_JSON)
                }
            }
        }
    }

    suspend fun setGemmaModelInfoJson(infoJson: String?) {
        context.settingsDataStore.edit { prefs ->
            if (infoJson == null) {
                prefs.remove(Keys.GEMMA_MODEL_INFO_JSON)
            } else {
                prefs[Keys.GEMMA_MODEL_INFO_JSON] = infoJson
            }
        }
    }

    suspend fun setGemmaBackend(backend: AcceleratorBackend) {
        context.settingsDataStore.edit { it[Keys.GEMMA_BACKEND] = backend.name }
    }

    suspend fun setEmbeddingModel(
        path: String?,
        name: String?,
        signature: String?,
        infoJson: String? = null,
    ) {
        context.settingsDataStore.edit { prefs ->
            if (path == null) {
                prefs.remove(Keys.EMBEDDING_MODEL_PATH)
                prefs.remove(Keys.EMBEDDING_MODEL_NAME)
                prefs.remove(Keys.EMBEDDING_MODEL_SIGNATURE)
                prefs.remove(Keys.EMBEDDING_MODEL_INFO_JSON)
            } else {
                prefs[Keys.EMBEDDING_MODEL_PATH] = path
                prefs[Keys.EMBEDDING_MODEL_NAME] = name ?: path.substringAfterLast('/')
                prefs[Keys.EMBEDDING_MODEL_SIGNATURE] = signature.orEmpty()
                if (infoJson != null) {
                    prefs[Keys.EMBEDDING_MODEL_INFO_JSON] = infoJson
                } else {
                    prefs.remove(Keys.EMBEDDING_MODEL_INFO_JSON)
                }
            }
        }
    }

    suspend fun setEmbeddingModelInfoJson(infoJson: String?) {
        context.settingsDataStore.edit { prefs ->
            if (infoJson == null) {
                prefs.remove(Keys.EMBEDDING_MODEL_INFO_JSON)
            } else {
                prefs[Keys.EMBEDDING_MODEL_INFO_JSON] = infoJson
            }
        }
    }

    suspend fun setEmbeddingBackend(backend: AcceleratorBackend) {
        context.settingsDataStore.edit { it[Keys.EMBEDDING_BACKEND] = backend.name }
    }

    suspend fun setParakeetModel(
        path: String?,
        name: String?,
        signature: String?,
        infoJson: String? = null,
    ) {
        context.settingsDataStore.edit { prefs ->
            if (path == null) {
                prefs.remove(Keys.PARAKEET_MODEL_PATH)
                prefs.remove(Keys.PARAKEET_MODEL_NAME)
                prefs.remove(Keys.PARAKEET_MODEL_SIGNATURE)
                prefs.remove(Keys.PARAKEET_MODEL_INFO_JSON)
            } else {
                prefs[Keys.PARAKEET_MODEL_PATH] = path
                prefs[Keys.PARAKEET_MODEL_NAME] = name ?: path.substringAfterLast('/')
                prefs[Keys.PARAKEET_MODEL_SIGNATURE] = signature.orEmpty()
                if (infoJson != null) {
                    prefs[Keys.PARAKEET_MODEL_INFO_JSON] = infoJson
                } else {
                    prefs.remove(Keys.PARAKEET_MODEL_INFO_JSON)
                }
            }
        }
    }

    suspend fun setParakeetModelInfoJson(infoJson: String?) {
        context.settingsDataStore.edit { prefs ->
            if (infoJson == null) {
                prefs.remove(Keys.PARAKEET_MODEL_INFO_JSON)
            } else {
                prefs[Keys.PARAKEET_MODEL_INFO_JSON] = infoJson
            }
        }
    }

    suspend fun setParakeetBackend(backend: AcceleratorBackend) {
        context.settingsDataStore.edit { it[Keys.PARAKEET_BACKEND] = backend.name }
    }

    suspend fun setTranscriptionLanguage(language: String) {
        val trimmed = language.trim().ifEmpty { "English" }
        context.settingsDataStore.edit { it[Keys.TRANSCRIPTION_LANGUAGE] = trimmed }
    }

    suspend fun setDeleteOriginalModelAfterImport(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.DELETE_ORIGINAL_MODEL_AFTER_IMPORT] = enabled }
    }

    suspend fun setIndexingReminderEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.INDEXING_REMINDER_ENABLED] = enabled }
    }

    suspend fun setIndexingReminderIntervalHours(hours: Int) {
        context.settingsDataStore.edit { it[Keys.INDEXING_REMINDER_INTERVAL_HOURS] = hours.coerceIn(1, 24) }
    }

    suspend fun setIndexingReminderWindow(startHour: Int, endHour: Int) {
        context.settingsDataStore.edit {
            it[Keys.INDEXING_REMINDER_START_HOUR] = startHour.coerceIn(0, 23)
            it[Keys.INDEXING_REMINDER_END_HOUR] = endHour.coerceIn(0, 23)
        }
    }

    suspend fun applyRestoredSettings(restored: AppSettings) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.AUDIO_SOURCE] = restored.audioSource.name
            prefs[Keys.SAMPLE_RATE] = restored.sampleRate.name
            prefs[Keys.ENCODING] = restored.encoding.name
            prefs[Keys.CHANNEL_MODE] = restored.channelMode.name
            if (restored.preferredInputDeviceId == null) {
                prefs.remove(Keys.PREFERRED_INPUT_DEVICE_ID)
            } else {
                prefs[Keys.PREFERRED_INPUT_DEVICE_ID] = restored.preferredInputDeviceId
            }
            prefs[Keys.PREFER_EXTERNAL_MICROPHONE] = restored.preferExternalMicrophone
            prefs[Keys.HOLD_THRESHOLD_MS] = restored.holdThresholdMs.coerceIn(150L, 600L)
            prefs[Keys.MULTI_PRESS_WINDOW_MS] = restored.multiPressWindowMs.coerceIn(200L, 450L)
            prefs[Keys.HAPTICS_ENABLED] = restored.hapticsEnabled
            prefs[Keys.RECORDING_POPUP_ENABLED] = restored.recordingPopupEnabled
            prefs[Keys.POPUP_VERTICAL_OFFSET_DP] = restored.popupVerticalOffsetDp.coerceIn(-48, 48)
            prefs[Keys.ALSO_SAVE_TIMELINE_SCREENSHOTS_TO_GALLERY] = restored.alsoSaveTimelineScreenshotsToGallery
            prefs[Keys.NATIVE_KEY_OFF_CONFIRMED] = restored.nativeKeyOffConfirmed
            prefs[Keys.BATTERY_STEP_SKIPPED] = restored.batteryStepSkipped
            prefs[Keys.GEMMA_BACKEND] = restored.gemmaBackend.name
            prefs[Keys.EMBEDDING_BACKEND] = restored.embeddingBackend.name
            prefs[Keys.PARAKEET_BACKEND] = restored.parakeetBackend.name
            prefs[Keys.TRANSCRIPTION_LANGUAGE] = restored.transcriptionLanguage.trim().ifEmpty { "English" }
            prefs[Keys.DELETE_ORIGINAL_MODEL_AFTER_IMPORT] = restored.deleteOriginalModelAfterImport
            prefs[Keys.INDEXING_REMINDER_ENABLED] = restored.indexingReminderEnabled
            prefs[Keys.INDEXING_REMINDER_INTERVAL_HOURS] = restored.indexingReminderIntervalHours.coerceIn(1, 24)
            prefs[Keys.INDEXING_REMINDER_START_HOUR] = restored.indexingReminderStartHour.coerceIn(0, 23)
            prefs[Keys.INDEXING_REMINDER_END_HOUR] = restored.indexingReminderEndHour.coerceIn(0, 23)
            // Keep existing local model paths if present, or restore only verified model files
            // located strictly inside UsySnap's private `models/` directories.
            val allowedModelsDirs = listOfNotNull(
                runCatching { File(context.filesDir, "models").canonicalFile }.getOrNull(),
                runCatching { context.getExternalFilesDir("models")?.canonicalFile }.getOrNull(),
            )
            fun isVerifiedManagedModelPath(path: String?, expectedExtension: String): Boolean {
                if (path.isNullOrBlank() || allowedModelsDirs.isEmpty()) return false
                val file = File(path)
                if (!file.isFile || !file.name.endsWith(expectedExtension, ignoreCase = true)) return false
                val canonicalParent = runCatching { file.canonicalFile.parentFile }.getOrNull() ?: return false
                return canonicalParent in allowedModelsDirs
            }

            if (isVerifiedManagedModelPath(restored.gemmaModelPath, ".litertlm")) {
                val safePath = restored.gemmaModelPath!!
                if (prefs[Keys.GEMMA_MODEL_PATH] != safePath ||
                    prefs[Keys.GEMMA_MODEL_SIGNATURE] != restored.gemmaModelSignature.orEmpty()
                ) {
                    prefs.remove(Keys.GEMMA_MODEL_INFO_JSON)
                }
                prefs[Keys.GEMMA_MODEL_PATH] = safePath
                prefs[Keys.GEMMA_MODEL_NAME] = restored.gemmaModelName ?: safePath.substringAfterLast('/')
                prefs[Keys.GEMMA_MODEL_SIGNATURE] = restored.gemmaModelSignature.orEmpty()
            }
            if (isVerifiedManagedModelPath(restored.embeddingModelPath, ".litertlm")) {
                val safePath = restored.embeddingModelPath!!
                if (prefs[Keys.EMBEDDING_MODEL_PATH] != safePath ||
                    prefs[Keys.EMBEDDING_MODEL_SIGNATURE] != restored.embeddingModelSignature.orEmpty()
                ) {
                    prefs.remove(Keys.EMBEDDING_MODEL_INFO_JSON)
                }
                prefs[Keys.EMBEDDING_MODEL_PATH] = safePath
                prefs[Keys.EMBEDDING_MODEL_NAME] = restored.embeddingModelName ?: safePath.substringAfterLast('/')
                prefs[Keys.EMBEDDING_MODEL_SIGNATURE] = restored.embeddingModelSignature.orEmpty()
            }
            if (isVerifiedManagedModelPath(restored.parakeetModelPath, ".tflite")) {
                val safePath = restored.parakeetModelPath!!
                if (prefs[Keys.PARAKEET_MODEL_PATH] != safePath ||
                    prefs[Keys.PARAKEET_MODEL_SIGNATURE] != restored.parakeetModelSignature.orEmpty()
                ) {
                    prefs.remove(Keys.PARAKEET_MODEL_INFO_JSON)
                }
                prefs[Keys.PARAKEET_MODEL_PATH] = safePath
                prefs[Keys.PARAKEET_MODEL_NAME] = restored.parakeetModelName ?: safePath.substringAfterLast('/')
                prefs[Keys.PARAKEET_MODEL_SIGNATURE] = restored.parakeetModelSignature.orEmpty()
            }
        }
    }
}
