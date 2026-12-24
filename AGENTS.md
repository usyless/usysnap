# AGENTS.md — UsySnap

## Project Goal & Core Principles

**UsySnap** (`uk.usyless.usysnap`) is a single-device, ultra-efficient Android 17 utility built specifically for the **OPPO Find X9 Pro** to remap its hardware **Snap Key**.

When modifying or extending this codebase, strictly follow these principles:

1. **Android 17–Only & Modern Stack — Zero Legacy / Deprecated Code**
   - `minSdk = 37`, `targetSdk = 37`, `compileSdk = 37.2`, `buildToolsVersion = "37.0.0"`.
   - Use **Kotlin** with **AGP 9 built-in Kotlin** (do **not** apply `org.jetbrains.kotlin.android`; only apply `com.android.application`, `org.jetbrains.kotlin.plugin.compose`, and `org.jetbrains.kotlin.plugin.serialization`).
   - Always use the **latest stable official Jetpack / AndroidX / Compose BOM / Material 3 Expressive** libraries (`MaterialExpressiveTheme`, `MotionScheme.expressive()`, dynamic wallpaper colors, stateful `SliderState` / `rememberSliderState`).
   - Keep builds at **zero compiler warnings and zero deprecation warnings** (note Kotlin 2.5's stricter return-value and expression-body checks).
   - Avoid bloated icon/UI dependencies (use lean vector XML drawables in `res/drawable/` and lightweight manual DI in `UsySnapApp.kt` rather than KSP/Hilt).

2. **OPPO Find X9 Pro–Specific & Ultra-Efficient**
   - Do **not** generalize into a multi-OEM key remapper or add a key-finder UI.
   - **Zero idle battery drain**: Hold **no wake locks** when idle, perform **no polling**, and keep idle CPU at **`0.0%`**.
   - Keep `logcat` filtered in native `logd`/`logcat` so the JVM stays asleep until the Snap Key is physically pressed:
     ```text
     logcat -v brief -v uid -T 1 -b main,system --uid=1000 -e KEYCODE_ACTION_BUTTON_CLICK
     ```
   - **Verified Find X9 Pro ColorOS 17 quirk**: `ACTION_DOWN` is emitted under tag `D/KEYLOG_Notify` while `ACTION_UP` is emitted under `D/KEYLOG_PhoneWindowManagerExtImpl` (both `uid=1000`). Do **not** restrict `logcat` with `-s KEYLOG_PhoneWindowManagerExtImpl:V` or `ACTION_DOWN` will be missed.

3. **Minimal Permissions & No Network**
   - Never add `INTERNET`, wireless debugging / in-app ADB libraries, `SYSTEM_ALERT_WINDOW`, or `QUERY_ALL_PACKAGES`.
   - `READ_LOGS` is granted once via USB ADB from a PC ("lite" model).
   - `SnapScreenshotService` (`AccessibilityService`) must keep `canRetrieveWindowContent="false"` and zero subscribed accessibility event types (`accessibilityEventTypes` unset).
   - Verify permissions with `aapt2 dump permissions` after manifest or dependency changes.

4. **Future Extensibility**
   - Preserve the forward-compatible fields on `VoiceNote` (`transcript`, `summary`, `processingStatus`, `tags`) and `ScreenshotRecord` (`extractedText`, `processingStatus`), plus the `VoiceNoteProcessor` / `ScreenshotProcessor` hooks in `data/CapturePostProcessor.kt` for future transcription and screenshot OCR/AI features.

---

## Hardware & Android 17 Architecture Notes

- **Snap Key Action Mapping** (`snapkey/SnapKeyGestureController.kt`, `snapkey/SnapKeyListenerService.kt`):
  - **Single press** (screen on only, guarded by `PowerManager.isInteractive`): triggers native OPPO screenshot via `AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT`.
  - **Double press**: toggles rear flashlight via `TorchController` (`CameraManager.setTorchMode`, zero extra permissions, works screen-off).
  - **Triple press**: toggles hands-free voice recording (any single press immediately stops & saves with 0 ms delay).
  - **Press & hold**: starts recording at `holdThresholdMs` (default `280 ms`) and stops/saves on `ACTION_UP`.
- **Android 17 Background Microphone WIU Rule**:
  - `SnapKeyListenerService` starts **from the foreground** with `FOREGROUND_SERVICE_TYPE_SPECIAL_USE | FOREGROUND_SERVICE_TYPE_MICROPHONE` (when `RECORD_AUDIO` is granted).
  - `AudioRecord` is **only** instantiated and started during an active recording, so the green microphone privacy indicator only appears while recording.
- **Notifications**:
  - Do **not** re-post or update the ongoing foreground service notification on each screenshot or voice note. `POST_NOTIFICATIONS` is optional on Android 17; disabling the `Snap Key Listener` channel hides the ongoing notification without affecting background operation.
- **Audio Capture & Playback**:
  - `HighQualityAudioRecorder` always captures via `AudioRecord` (preserving `UNPROCESSED`, `CAMCORDER`, `VOICE_PERFORMANCE`, `VOICE_RECOGNITION`, `MIC`, `DEFAULT`, preferred `AudioDeviceInfo`, and live amplitude metering).
  - Compressed **AAC-LC M4A** (`256`/`192`/`128 kbps`) streams PCM-16 directly into `AacM4aStreamEncoder` (`MediaCodec` + `MediaMuxer`); lossless **WAV** supports 32-bit IEEE Float, 24-bit PCM, and 16-bit PCM.
  - **AudioTrack Float32 Gotcha**: `AudioTrack.write(ByteArray, ...)` returns `ERROR_INVALID_OPERATION` (`-3`) for `ENCODING_PCM_FLOAT`. `WavAudioPlayer` decodes float32 WAV chunks into a `FloatArray` and writes via `AudioTrack.write(FloatArray, ...)`, and uses `MediaPlayer` for `.m4a`.
- **Snap Key Edge Recording Popup** (`snapkey/SnapRecordingOverlay.kt`):
  - Rendered via `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY` inside `SnapScreenshotService` (no `SYSTEM_ALERT_WINDOW` needed, works over lock screen).
  - Default calibration for the Find X9 Pro's physical left-edge Snap Key: **`22.3%` down from screen top** (derived from 217 px top + 53 px height on 1060 px body, adjusted for symmetrical 1.15 mm bezels), with user vertical fine-tune (`-48 dp`..`+48 dp`) and live preview in Settings.

---

## Build, Test & Verification Commands

*(Check `AGENTS.local.md` if present for machine-specific SDK/ADB paths.)*

### Toolchain Requirements
- **JDK 25** (compiles with Java 21 source/target compatibility)
- **Android SDK**: `platform-tools`, `build-tools;37.0.0`, `platforms;android-37.2`
- **Gradle 9.9.4** (included via `./gradlew`)

### Gradle Tasks
```bash
# Run unit tests (AGP 9 uses testDebugUnitTest; there is no testReleaseUnitTest by default)
./gradlew testDebugUnitTest

# Build minified release APK -> release/UsySnap-v<version>-<code>-release.apk
./gradlew collectReleaseArtifacts

# Full clean verification
./gradlew clean testDebugUnitTest collectReleaseArtifacts

# Verify APK permissions (must NOT include INTERNET or SYSTEM_ALERT_WINDOW)
"$ANDROID_HOME/build-tools/37.0.0/aapt2" dump permissions release/UsySnap-*-release.apk

# Stop Gradle daemons when finished
./gradlew --stop
```

### ADB Device Commands
```bash
# Install release APK preserving data and permissions
adb install -r release/UsySnap-v1.0.0-1-release.apk

# Grant READ_LOGS once (requires ColorOS "Disable permission monitoring" / "Disable system optimisation")
adb shell pm grant uk.usyless.usysnap android.permission.READ_LOGS

# Launch app
adb shell am start -n uk.usyless.usysnap/.ui.MainActivity

# Inspect Snap Key system_server logcat output
adb logcat -d -v brief -v uid -b main,system --uid=1000 | grep -i -E "KEYLOG|ACTION_BUTTON"

# Inspect wake locks (should show zero UsySnap wake locks when idle)
adb shell dumpsys power | grep -i -E "usysnap|Wake Locks" -A 10
```

### GitHub Actions CI
- Workflow: `.github/workflows/ci-android.yml`
- Manually triggered (`workflow_dispatch`), intentionally **no Gradle caching**, Zulu JDK 25, installs `platform-tools`, `build-tools;37.0.0`, and `platforms;android-37.2`, runs `./gradlew testDebugUnitTest` and `./gradlew collectReleaseArtifacts`, and uploads `apk-release`.
