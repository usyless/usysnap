# UsySnap

A dedicated, Android 17–only, Material 3 Expressive utility for the **OPPO Find X9 Pro** that remaps the hardware **Snap Key** with minimal permissions and near-zero idle overhead:

- **Single press** (screen on only) → Triggers the **native OPPO ColorOS screenshot**, complete with OPPO's native animation, preview thumbnail, and scroll-screenshot toolbar.
- **Double press** → Toggles the **rear flashlight** (works with the screen off, zero extra permissions).
- **Triple press** → Toggles **hands-free voice recording** (press once to stop & save immediately).
- **Press & hold** → Records a high-quality voice note (**AAC M4A** or lossless **WAV**) using Android's `AudioRecord` API while the button is held, displays a live animated recording pill physically next to the left-edge Snap Key, and saves automatically when you release.

Inspired by the logcat mechanism in [snapkey-mapper](https://github.com/Damien-llado/snapkey-mapper), pared down to a "lite" PC-granted setup with **no `INTERNET` permission**, no wireless debugging stack, and a log reader tuned specifically for the OPPO Find X9 Pro.

---

## Key Design Choices

### 1. OPPO Find X9 Pro–Specific Log Reader
Instead of reading every log line across all apps and buffers, UsySnap launches a strictly filtered native `logcat` stream:

```bash
logcat -v brief -v uid -T 1 -b main,system --uid=1000 -e KEYCODE_ACTION_BUTTON_CLICK
```

- `--uid=1000` filters at the `logd` level to `system_server` only (prevents third-party apps from spoofing key presses and eliminates app log spam).
- `-e KEYCODE_ACTION_BUTTON_CLICK` filters inside native `logcat` so the app process stays asleep at ~0% CPU until you physically press the Snap Key.
- Real-time `ACTION_DOWN` + `ACTION_UP` tracking starts recording **while** you hold the button and stops the instant you release, while short taps fire screenshots with zero double-tap delay.

### 2. Minimal Permissions (No Internet, No Overlay, No Screen Reading)
- **`READ_LOGS`**: Granted once via ADB from your PC.
- **`RECORD_AUDIO`** & **`FOREGROUND_SERVICE_MICROPHONE`**: Used for press-and-hold `AudioRecord` capture. The service starts from the foreground with `specialUse | microphone` so Android 17 grants valid While-In-Use microphone capability, while `AudioRecord` is only opened during an active hold — meaning the **green microphone privacy dot only appears while you are actively holding the button**.
- **`AccessibilityService` (`SnapScreenshotService`)**: Configured with `canRetrieveWindowContent="false"` and zero subscribed event types. Used strictly for calling `performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)` and displaying the hardware-aligned recording animation pill via `TYPE_ACCESSIBILITY_OVERLAY` (so no `SYSTEM_ALERT_WINDOW` permission is needed).
- **No `INTERNET` permission**, no `SYSTEM_ALERT_WINDOW`, no `QUERY_ALL_PACKAGES`.

### 3. Studio-Grade `AudioRecord` Capture
Configurable directly inside **Audio & Key**:
- **Input Source**: `UNPROCESSED` (raw mic without AGC/NS/voice-band filtering, with hardware capability detection), `CAMCORDER` (often engages OPPO's wide-frequency high-SNR video mic path), `VOICE_PERFORMANCE`, `VOICE_RECOGNITION`, `MIC`, and `DEFAULT`.
- **Format**: Compressed high-quality **AAC-LC M4A** (**256 kbps**, **192 kbps**, **128 kbps**, encoded in real time from `AudioRecord` via `MediaCodec` + `MediaMuxer`) or uncompressed lossless **WAV** (**32-bit IEEE Float**, **24-bit PCM**, **16-bit PCM**).
- **Sample Rate & Channels**: `48 kHz` (native Android hardware rate), `96 kHz` (WAV), `44.1 kHz`, `16 kHz`; Mono or Stereo.
- **Preferred Input Device**: Auto or any enumerated `AudioDeviceInfo` microphone.
- **Built-in Player**: Native playback for both `.m4a` (`MediaPlayer`) and `.wav` (`AudioTrack`, supporting 16-bit, 24-bit, and 32-bit Float) with interactive waveform scrubbing and `FileProvider` sharing.

### 4. Extensible Architecture (Future Transcription & Screenshot Processing)
- `VoiceNote` records include forward-compatible `transcript`, `summary`, `processingStatus`, and `tags` fields persisted alongside the uncompressed WAV files.
- `VoiceNoteProcessor` and `ScreenshotProcessor` hooks in `uk.usyless.usysnap.data.CapturePostProcessor` allow plugging in on-device or API transcription / OCR pipelines later without rewriting capture or storage.

---

## First-Time Setup on OPPO Find X9 Pro (ColorOS 17 / Android 17)

The app detects missing permissions automatically and walks you through each step on the home screen:

1. **Install the APK** (from GitHub Actions artifact or local build).
   - Because it is sideloaded outside the Play Store, open **App Info → ⋮ (top right) → Allow restricted settings** so Android lets you enable the Accessibility Service.
2. **Grant `READ_LOGS` once from your PC**:
   - Enable **Developer options** (*Settings → About device → Version → tap Build number 7 times*).
   - Turn on **USB debugging**.
   - On ColorOS, turn on **Disable permission monitoring** (named **Disable system optimisation** on some builds — switch system language to English temporarily if it is hidden; if you toggled it off and back on, reboot once before granting).
   - Connect via USB and run:
     ```bash
     adb shell pm grant uk.usyless.usysnap android.permission.READ_LOGS
     ```
3. **Enable Native Screenshot Service**:
   - Open **Accessibility → Downloaded apps → UsySnap Screenshot Trigger** and turn it on.
4. **Allow Microphone & Notifications** when prompted in UsySnap.
5. **Disable ColorOS's Native Snap Key Action**:
   - In Phone Settings, search **Snap Key** and set it to **None / No action** so ColorOS doesn't run a second action alongside UsySnap.
6. **Keep Alive on ColorOS**:
   - Exempt UsySnap from battery optimization, set **Battery usage → Allow background activity / No restrictions**, and lock UsySnap in Recent Apps.
7. **Tap Start Listening** in UsySnap (and accept Android's one-time log access prompt). After a reboot, tap the resume notification or the **UsySnap** Quick Settings tile to re-attach the listener from the foreground.

---

## Building

### Requirements
- JDK 25 (compiled for Java 21 bytecode)
- Android SDK Platform `android-37.2` & Build-Tools `37.0.0`
- Gradle 9.9.4 (included via `./gradlew`)

### Local Commands
```bash
# Run unit tests
./gradlew testDebugUnitTest

# Build release APK into release/UsySnap-v1.0.0-1-release.apk
./gradlew collectReleaseArtifacts
```

### GitHub Actions
Trigger **Actions → Android Release Build → Run workflow** manually to run unit tests and produce the release APK artifact (`apk-release`).

Optional repository secrets for signed releases (`RELEASE_KEYSTORE_FILE` as base64, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`); without them, CI outputs a debug-signed release APK.

---

## License

MIT — see [LICENSE](LICENSE).
