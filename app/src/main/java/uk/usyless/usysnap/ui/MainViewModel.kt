package uk.usyless.usysnap.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.audio.AudioDeviceInspector
import uk.usyless.usysnap.audio.AudioHardwareCapabilities
import uk.usyless.usysnap.audio.LiveRecordingState
import uk.usyless.usysnap.audio.PlaybackState
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.AudioEncodingOption
import uk.usyless.usysnap.data.AudioSourceOption
import uk.usyless.usysnap.data.ChannelModeOption
import uk.usyless.usysnap.data.SampleRateOption
import uk.usyless.usysnap.data.VoiceNote
import uk.usyless.usysnap.snapkey.ListenerStatus
import uk.usyless.usysnap.snapkey.SnapKeyListenerService
import uk.usyless.usysnap.snapkey.SnapScreenshotService
import uk.usyless.usysnap.system.SetupChecker
import uk.usyless.usysnap.system.SetupStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as UsySnapApp
    private val container = app.container

    val settings: StateFlow<AppSettings> = container.settingsRepository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val listenerStatus: StateFlow<ListenerStatus> = SnapKeyListenerService.statusFlow
    val recordingState: StateFlow<LiveRecordingState> = container.audioRecorder.state
    val recordings: StateFlow<List<VoiceNote>> = container.voiceNoteRepository.notes
    val playbackState: StateFlow<PlaybackState> = container.audioPlayer.state

    private val refreshTick = MutableStateFlow(0)

    val setupStatus: StateFlow<SetupStatus> = combine(
        settings,
        SnapScreenshotService.connectedFlow,
        refreshTick,
    ) { currentSettings, _, _ ->
        SetupChecker.check(app, currentSettings)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        SetupChecker.check(app, AppSettings()),
    )

    private val _hardwareCapabilities = MutableStateFlow(AudioDeviceInspector.inspect(app))
    val hardwareCapabilities: StateFlow<AudioHardwareCapabilities> = _hardwareCapabilities.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    fun refreshSystemState() {
        refreshTick.value += 1
        _hardwareCapabilities.value = AudioDeviceInspector.inspect(app)
    }

    fun startListener() {
        val status = SetupChecker.check(app, settings.value)
        if (!status.hasReadLogs) {
            _messages.tryEmit("Grant READ_LOGS via ADB first.")
            return
        }
        viewModelScope.launch {
            container.settingsRepository.setListenerDesired(true)
            SnapKeyListenerService.start(app)
        }
    }

    fun stopListener() {
        viewModelScope.launch {
            container.settingsRepository.setListenerDesired(false)
            SnapKeyListenerService.stop(app)
        }
    }

    fun restartListener() {
        val status = SetupChecker.check(app, settings.value)
        if (!status.hasReadLogs) {
            _messages.tryEmit("Grant READ_LOGS via ADB first.")
            return
        }
        viewModelScope.launch {
            SnapKeyListenerService.stop(app)
            delay(350L)
            container.settingsRepository.setListenerDesired(true)
            SnapKeyListenerService.start(app)
            _messages.tryEmit("Listener restarted")
        }
    }

    fun testScreenshot() {
        val ok = SnapScreenshotService.takeNativeScreenshot()
        if (!ok) {
            _messages.tryEmit("Enable UsySnap Screenshot Trigger in Accessibility settings first.")
        }
    }

    fun startTestRecording() {
        viewModelScope.launch {
            container.audioPlayer.stop()
            val ok = container.audioRecorder.start(settings.value)
            if (!ok) {
                _messages.tryEmit(container.audioRecorder.state.value.lastError ?: "Could not start recording.")
            }
        }
    }

    fun stopTestRecording() {
        viewModelScope.launch {
            val saved = container.audioRecorder.stopAndSave()
            if (saved != null) {
                val secs = "%.1fs".format(saved.durationMs / 1000.0)
                _messages.tryEmit("Saved test recording ($secs)")
            }
        }
    }

    fun togglePlay(note: VoiceNote) {
        viewModelScope.launch {
            container.audioPlayer.togglePlay(note.id, container.voiceNoteRepository.audioFileFor(note))
        }
    }

    fun seekPlay(note: VoiceNote, fraction: Float) {
        viewModelScope.launch {
            container.audioPlayer.seekTo(note.id, container.voiceNoteRepository.audioFileFor(note), fraction)
        }
    }

    fun renameNote(note: VoiceNote, newTitle: String) {
        viewModelScope.launch {
            container.voiceNoteRepository.renameNote(note.id, newTitle)
        }
    }

    fun deleteNote(note: VoiceNote) {
        viewModelScope.launch {
            if (playbackState.value.noteId == note.id) {
                container.audioPlayer.stop()
            }
            container.voiceNoteRepository.deleteNote(note.id)
            _messages.tryEmit("Deleted recording")
        }
    }

    fun buildShareIntent(note: VoiceNote): Intent {
        val uri = container.voiceNoteRepository.shareUriFor(note)
        return Intent(Intent.ACTION_SEND).apply {
            type = note.encoding.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, note.title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun setAudioSource(source: AudioSourceOption) {
        viewModelScope.launch { container.settingsRepository.setAudioSource(source) }
    }

    fun setSampleRate(rate: SampleRateOption) {
        viewModelScope.launch { container.settingsRepository.setSampleRate(rate) }
    }

    fun setEncoding(encoding: AudioEncodingOption) {
        viewModelScope.launch { container.settingsRepository.setEncoding(encoding) }
    }

    fun setChannelMode(mode: ChannelModeOption) {
        viewModelScope.launch { container.settingsRepository.setChannelMode(mode) }
    }

    fun setPreferredInputDevice(deviceId: Int?) {
        viewModelScope.launch { container.settingsRepository.setPreferredInputDeviceId(deviceId) }
    }

    fun setHoldThresholdMs(ms: Long) {
        viewModelScope.launch { container.settingsRepository.setHoldThresholdMs(ms) }
    }

    fun setMultiPressWindowMs(ms: Long) {
        viewModelScope.launch { container.settingsRepository.setMultiPressWindowMs(ms) }
    }

    fun stopActiveRecording() {
        if (listenerStatus.value.isRunning) {
            SnapKeyListenerService.stopActiveRecording(app)
        } else {
            stopTestRecording()
        }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setHapticsEnabled(enabled) }
    }

    fun setRecordingPopupEnabled(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.setRecordingPopupEnabled(enabled) }
    }

    fun setPopupVerticalOffsetDp(offsetDp: Int) {
        SnapScreenshotService.updateOverlayOffset(offsetDp)
        viewModelScope.launch { container.settingsRepository.setPopupVerticalOffsetDp(offsetDp) }
    }

    fun previewRecordingPopup(offsetDp: Int = settings.value.popupVerticalOffsetDp) {
        val ok = SnapScreenshotService.showOverlayPreview(offsetDp)
        if (!ok) {
            _messages.tryEmit("Enable UsySnap Accessibility Service first to preview the edge popup.")
        }
    }

    fun setNativeKeyOffConfirmed(confirmed: Boolean) {
        viewModelScope.launch { container.settingsRepository.setNativeKeyOffConfirmed(confirmed) }
    }

    fun setBatteryStepSkipped(skipped: Boolean) {
        viewModelScope.launch { container.settingsRepository.setBatteryStepSkipped(skipped) }
    }

    fun showMessage(text: String) {
        _messages.tryEmit(text)
    }

    override fun onCleared() {
        viewModelScope.launch { container.audioPlayer.stop() }
        super.onCleared()
    }
}
