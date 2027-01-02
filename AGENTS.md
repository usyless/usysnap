# AGENTS.md — UsySnap

## Project Goal & Core Principles

**UsySnap** (`uk.usyless.usysnap`) is a single-device, ultra-efficient Android 17 utility built specifically for the **OPPO Find X9 Pro** to remap its hardware **Snap Key** and provide a 100% offline, on-device **Mind Timeline** using **LiteRT / LiteRT-LM** (`Parakeet TDT 0.6B v3` + `Gemma 4 E4B` + Text + Vision `EmbeddingGemma 2`).

When modifying or extending this codebase, strictly follow these principles:

1. **Android 17–Only & Modern Stack — Zero Legacy / Deprecated Code**
   - `minSdk = 37`, `targetSdk = 37`, `compileSdk = 37.2`, `buildToolsVersion = "37.0.0"`.
   - Use **Kotlin** with **AGP 9 built-in Kotlin** (do **not** apply `org.jetbrains.kotlin.android`; only apply `com.android.application`, `org.jetbrains.kotlin.plugin.compose`, and `org.jetbrains.kotlin.plugin.serialization`).
   - Always use the **latest stable official Jetpack / AndroidX / Compose BOM / Material 3 Expressive** libraries (`MaterialExpressiveTheme`, `MotionScheme.expressive()`, dynamic wallpaper colors, stateful `SliderState` / `rememberSliderState`).
   - Keep builds at **zero compiler warnings and zero deprecation warnings** (note Kotlin 2.5's stricter return-value and expression-body checks).
   - Avoid bloated icon/UI/DI dependencies (use lean vector XML drawables in `res/drawable/`, WAL-mode SQLite directly without Room/KSP, and lightweight manual DI in `UsySnapApp.kt`).

2. **OPPO Find X9 Pro–Specific & Ultra-Efficient**
   - Do **not** generalize into a multi-OEM key remapper or add a key-finder UI.
   - **Zero idle battery drain**: Hold **no wake locks** when idle, perform **no background indexing or persistent polling**, and keep idle CPU at **`0.0%`**.
   - Keep `logcat` filtered in native `logd`/`logcat` so the JVM stays asleep until the Snap Key is physically pressed:
     ```text
     logcat -v brief -v uid -T 1 -b main,system --uid=1000 -e KEYCODE_ACTION_BUTTON_CLICK
     ```
   - **Verified Find X9 Pro ColorOS 17 quirks**:
     - `ACTION_DOWN` is emitted under tag `D/KEYLOG_Notify` while `ACTION_UP` is emitted under `D/KEYLOG_PhoneWindowManagerExtImpl` (both `uid=1000`). Do **not** restrict `logcat` with `-s KEYLOG_PhoneWindowManagerExtImpl:V` or `ACTION_DOWN` will be missed.
     - ColorOS 17 saves native screenshots to `/sdcard/Pictures/Screenshots/` (and legacy screenshots in `/sdcard/DCIM/Screenshots/`). UsySnap has **zero** native screenshot polling or `ContentObserver` loops: `ScreenshotWorkflowController` encodes a lossless PNG in memory and routes it cleanly — tapping **Store in Timeline** saves privately inside `files/photos/` only by default (or also saves to `Pictures/Screenshots/` when `alsoSaveTimelineScreenshotsToGallery` is enabled in Settings), while dismissing, sharing, or editing without storing commits it to `Pictures/Screenshots/` via `MediaStore`.
     - Android 17 enforces a `Self-trigger check` in `VoiceInteractionManagerService` (`VIS self trigger not allowed`) that blocks background `VoiceInteractionService.showSession(..., SHOW_WITH_SCREENSHOT)` calls, so `AccessibilityService.takeScreenshot()` (`canTakeScreenshot="true"`, `canRetrieveWindowContent="false"`, `eventTypes` unset) is the clean, zero-focus-steal, zero-idle-CPU path for hardware-button lossless PNG screenshots.
     - Android's platform SQLite on Find X9 Pro does **not** include the `fts5` module (`SQLiteException: no such module: fts5`). UsySnap uses standalone **`androidx.sqlite:sqlite-bundled`** (`BundledSQLiteDriver`, no Room/KSP overhead, `arm64-v8a` only) to ship the latest SQLite with native **`fts5`** (`tokenize='porter unicode61 remove_diacritics 2'`, `prefix='2 3'`, weighted `bm25()`).
     - ColorOS 17's `SideGestureDetector` does **not** stream live `onBackProgressed` updates for in-app `TYPE_CALLBACK` (`PredictiveBackHandler` / `OnBackAnimationCallback`), whereas real Activity transitions (`TYPE_CROSS_ACTIVITY`) natively animate live finger-tracked predictive back progress via `CrossActivityBackAnimation` / `CrossBackAnimationExt`. Mind Space Chat (`ui/MindChatActivity.kt`), Saved Chats (`ui/SavedChatsActivity.kt`), Insights (`ui/InsightsActivity.kt`), and Hidden Insights (`ui/HiddenInsightsActivity.kt`) are therefore dedicated `ComponentActivity` screens backed by the process-scoped `ui/MindSpaceCoordinator.kt` in `AppContainer`.

3. **Minimal Permissions & No Network**
   - Never add `INTERNET`, wireless debugging / in-app ADB libraries, `SYSTEM_ALERT_WINDOW`, or `QUERY_ALL_PACKAGES`.
   - `READ_LOGS` is granted once via USB ADB from a PC ("lite" model).
   - `READ_MEDIA_IMAGES` is optional for new UsySnap-owned PNG screenshots and kept for pruning/trashing older ColorOS screenshots already in the Timeline (`MediaStore.createTrashRequest`).
   - `SnapScreenshotService` (`AccessibilityService`) must keep `canRetrieveWindowContent="false"`, `canPerformGestures="false"`, and zero subscribed accessibility event types (`accessibilityEventTypes` unset), with only `canTakeScreenshot="true"` enabled.
   - Verify permissions with `aapt2 dump permissions` after manifest or dependency changes.

4. **Strict On-Device AI Memory & Process Isolation**
   - **Isolated `:ai` process (`ai/AiWorkerService.kt`, `android:process=":ai"`)**: ALL LiteRT & LiteRT-LM native calls (`CompiledModel`, `Environment`, `Engine`, `EmbeddingEngine`, `ModelInfo`) run exclusively inside `:ai` — the main process (hosting the 24/7 `SnapKeyListenerService`) must NEVER load `liblitertlm_jni.so`, `libLiteRt.so`, vendor OpenCL, or MediaTek NPU drivers.
   - After indexing or model inspection completes, `AiWorkerClient` unbinds and shuts down `:ai` immediately (`~1.5 s`, `Process.killProcess(Process.myPid())`). After search or Mind Space chat, `:ai` temporarily keeps the active model warm for up to **90 seconds** while in the foreground (with a clickable `(Warm) ×` pill to unload manually) for instant follow-ups, and shuts down immediately on idle timeout or when the app truly backgrounds (`UsySnapApp` `ActivityLifecycleCallbacks` tracking `startedActivityCount == 0` across `MainActivity`, `MindChatActivity`, and `SavedChatsActivity` -> `notifyAppBackgrounded()`) so Linux reclaims 100% of C++, `mmap`, NPU, and Mali OpenCL GPU memory when idle/backgrounded.
   - **Never load multiple models at once & never run queries in parallel**: `LiteRtModelManager` enforces a single `inferenceMutex` and strictly closes any active engine (`ParakeetAsrEngine`, `Engine`, or `EmbeddingEngine`) before loading another.
   - **Never access DataStore from `:ai`**: Pass AI settings inside the IPC `Bundle` (`AiSettingsPayload`). `UsySnapApp.onCreate()` short-circuits when `getProcessName().endsWith(":ai")`.
   - **LiteRT / OpenCL / R8 requirements**: Use `com.google.ai.edge.litert:litert-api:2.5.0` alongside `litertlm-android` and `litert-npu-runtime-mediatek:2.5.0` (do **not** add `com.google.ai.edge.litert:litert`, which causes an Android manifest namespace conflict `com.google.ai.edge.litert.impl` with `litert-ynnpack:2.5.0`). Keep `<uses-native-library android:name="libOpenCL.so" android:required="false" />` and `<uses-native-library android:name="libvndksupport.so" android:required="false" />` inside `<application>` in `AndroidManifest.xml`, `jniLibs.useLegacyPackaging = true` in `app/build.gradle.kts`, and `-keep class com.google.ai.edge.litertlm.** { *; }` in `app/proguard-rules.pro`.

---

## Hardware & Android 17 Architecture Notes

- **Snap Key Action Mapping** (`snapkey/SnapKeyGestureController.kt`, `snapkey/SnapKeyListenerService.kt`):
  - **Single press** (screen on only, guarded by `PowerManager.isInteractive`; works on the lock screen as well): captures a full-resolution lossless PNG via `AccessibilityService.takeScreenshot()` (`snapkey/SnapScreenshotService.kt`, `snapkey/ScreenshotWorkflowController.kt`) and displays a ColorOS 17–calibrated floating preview (`snapkey/ScreenshotPreviewOverlay.kt`, `TYPE_ACCESSIBILITY_OVERLAY`): tapping **Store in Timeline** saves the PNG privately inside `files/photos/` only by default (with an optional Settings toggle `alsoSaveTimelineScreenshotsToGallery` — off by default — to also write a copy to `Pictures/Screenshots/`), whereas letting it auto-dismiss (4.5 s), tapping outside (`FLAG_WATCH_OUTSIDE_TOUCH`), swiping left, sharing, or tapping to open **ColorOS Photo Editor** (`com.coloros.gallery3d` `ACTION_EDIT`, fallback `ACTION_VIEW`) without storing commits the lossless PNG to `Pictures/Screenshots/` via `MediaStore`. Frame-calibrated against Find X9 Pro ColorOS 17 60 fps recordings (`1272×2772` @ `476 dpi`): `0..117 ms` linear pure-black scrim (`0% -> 15%`) snapping off at `117 ms`, followed by a `15% -> 0%` pure-white wash overlay on the card (`10 ms` hold + `220 ms` fade, lifting blacks without darkening whites), `290 ms` shrink (`PathInterpolator(0.10, 0.10, 0.10, 0.90)` over a `LinearInterpolator` `ValueAnimator`), flat matte `#404040` border (`0 -> 4.25 dp`, alpha `0 -> 255`, no rim/shadow), and stationary `#404040` pills (`42 dp` tall, `84 dp` wide, `82 dp` portrait bottom margin) composited **on top of** the shrinking card via `saveLayerAlpha` (`117..417 ms`).
  - **Double press**: toggles rear flashlight via `TorchController` (`CameraManager.setTorchMode`, zero extra permissions, works screen-off).
  - **Triple press**: toggles hands-free voice recording (any single press immediately stops & saves with 0 ms delay).
  - **Press & hold**: starts recording at `holdThresholdMs` (default `280 ms`) and stops/saves on `ACTION_UP`.
- **Android 17 Background Microphone WIU Rule**:
  - `SnapKeyListenerService` starts **from the foreground** with `FOREGROUND_SERVICE_TYPE_SPECIAL_USE | FOREGROUND_SERVICE_TYPE_MICROPHONE` (when `RECORD_AUDIO` is granted).
  - `AudioRecord` is **only** instantiated and started during an active recording, so the green microphone privacy indicator only appears while recording.
- **Notifications**:
  - Do **not** re-post or update the ongoing foreground service notification on each screenshot or voice note. `POST_NOTIFICATIONS` is optional on Android 17; disabling the `Snap Key Listener` channel hides the ongoing notification without affecting background operation.
- **Audio Capture, Playback & Parakeet TDT ASR Pipeline**:
  - `HighQualityAudioRecorder` always captures via `AudioRecord` (preserving `UNPROCESSED`, `CAMCORDER`, `VOICE_PERFORMANCE`, `VOICE_RECOGNITION`, `MIC`, `DEFAULT`, preferred `AudioDeviceInfo`, and live amplitude metering).
  - Compressed **AAC-LC M4A** (`256`/`192`/`128 kbps`) streams PCM-16 directly into `AacM4aStreamEncoder`; lossless **WAV** supports 32-bit IEEE Float, 24-bit PCM, and 16-bit PCM.
  - **AudioTrack Float32 Gotcha**: `AudioTrack.write(ByteArray, ...)` returns `ERROR_INVALID_OPERATION` (`-3`) for `ENCODING_PCM_FLOAT`. `WavAudioPlayer` decodes float32 WAV chunks into a `FloatArray` and writes via `AudioTrack.write(FloatArray, ...)`, and uses `MediaPlayer` for `.m4a`.
  - **Parakeet TDT 0.6B v3 LiteRT ASR** (`ai/ParakeetAsrEngine.kt`, `ai/ParakeetMelSpectrogram.kt`, `ai/ParakeetTokenMerger.kt`, `ai/ParakeetTokenizer.kt`, `assets/parakeet_v3_vocab.txt`): Voice transcription is handled exclusively by `parakeet-tdt-0.6b-v3` (`.tflite`, 25 European languages with automatic language detection, punctuation, and capitalization; MT6993 NPU default with CPU/GPU fallback). `AudioChunker.decodeToMono16kFloatForAsr()` + `AudioSpeechEnhancer` decodes any WAV/M4A in 32-bit float with 6th-order Butterworth anti-aliased downsampling to 16 kHz mono and runs speech clarity DSP (DC removal + 85 Hz HPF, gentle decision-directed Wiener denoising, adaptive de-muffle 3.1 kHz presence / 260 Hz mud EQ, soft-knee compressor + -18 dBFS active-speech RMS normalization + `tanh` soft limiter, silence trimming + long-gap compaction). `ParakeetMelSpectrogram` computes pure-Kotlin 128-bin Slaney log-mel features (`[128, 500]`, 0.97 pre-emphasis, 512 FFT, 25 ms Hann window, 10 ms hop, reflect center-padding, per-band mean/std across valid frames) over 5 s sliding windows (2 s overlap / 3 s step). `ParakeetAsrEngine` runs stateful `encode` → `decode` → `decode_1` via LiteRT `CompiledModel` + `Environment.create(BuiltinNpuAcceleratorProvider(context))` (always pairing `Accelerator.CPU` fallback for non-delegated ops like LSTM decode and keeping dedicated per-signature `TensorBuffer`s so NPU dispatch registrations stay valid across signature transitions), detokenizes via `ParakeetTokenizer` over the 54 KB bundled `assets/parakeet_v3_vocab.txt` (avoiding a 36 MB native C++ tokenizer), and merges overlapping windows with timestamp-aligned Levenshtein alignment in `ParakeetTokenMerger`.
- **On-Device AI Storage, Scalability & Search** (`data/TimelineDatabase.kt`, `data/TimelineRepository.kt`, `data/DataBackupManager.kt`, `ai/TimelineIndexer.kt`, `ai/TimelineSearchEngine.kt`, `ui/components/TimelineFastScrollbar.kt`):
  - Standalone bundled WAL-mode SQLite (`androidx.sqlite:sqlite-bundled`, `usysnap_timeline.db` v4 with `PRAGMA busy_timeout = 5000` and `BEGIN IMMEDIATE` writes) stores `timeline_items` (`VOICE_NOTE`, `SCREENSHOT`, `PHOTO`, `TEXT_NOTE`, including `asr_model_sig`), `timeline_chunks` (256d MRL binary little-endian Float32 L2-normalized vectors), `timeline_fts` (`fts5` with Porter stemming & weighted `bm25()`), `timeline_suggestions`, and `saved_chats`.
  - **Manual Timeline inputs**: Gallery photos are multi-imported via zero-permission `PickMultipleVisualMedia` into internal `files/photos/` (`TimelineItemType.PHOTO`, indexed with Gemma 4 + EmbeddingGemma 2 vision just like screenshots); written messages are stored as `TimelineItemType.TEXT_NOTE` (summarized/tagged/embedded on Index; `purgeAllAiIndex()` preserves `TEXT_NOTE.content_text`).
  - **Global Backup (`data/DataBackupManager.kt`)**: Exports and restores all timeline items, voice recordings, imported photos, bundled MediaStore screenshot copies, thumbnails, binary embeddings, suggestions, saved chats, and preferences (including `parakeetBackend`) in a single offline `.zip` archive via SAF (excluding `.litertlm` / `.tflite` model weights).
  - **Calendar & Google Tasks Scheduling (`system/ScheduleIntentHelper.kt`, `system/DateTimeHintParser.kt`)**: Timed Mind Space suggestions and expanded Timeline items with extracted `datesOrTimes` expose zero-permission **Calendar** (unified `Intent.ACTION_INSERT` with `CalendarContract.Events.CONTENT_URI` + explicit MIME `vnd.android.cursor.dir/event` targeting Google Calendar when present, pre-filled via `DateTimeHintParser`) and **Task** (`Intent.ACTION_CREATE_REMINDER` / `ACTION_SEND` targeting `com.google.android.apps.tasks`, declared via narrow `<queries>` entries) actions.
  - **Gated Unindexed Reminder Notifications (`system/IndexingReminderScheduler.kt`, `system/IndexingReminderReceiver.kt`)**: Non-waking inexact `AlarmManager.RTC` windows (default every 4 h inside `12:00`–`00:00`, configurable in Settings) check `countUnindexedItems()` without spawning `:ai`, require all 3 mandatory models (`checkRequiredModels`), skip posting if `NOTIFICATION_ID_INDEX_REMINDER` is already in `NotificationManager.activeNotifications`, and cancel both alarm and notification whenever 0 unindexed items remain. The Timeline nav badge displays `countUnindexedItems()`.
  - **Scalable timeline**: `TimelineRepository` applies incremental in-memory updates instead of full-table SQLite reloads on single-item mutations; `AiWorkerClient` debounces `MSG_TIMELINE_UPDATED` reloads with `pruneDeletedMedia = false`; `TimelineScreen` precomputes day grouping off the main thread (`Dispatchers.Default`), uses explicit `LazyColumn` `contentType`s and single-decode screenshot thumbnails, and provides a right-edge draggable date scrollbar (`TimelineFastScrollbar`).
  - **Mandatory 3-Model Architecture & EmbeddingGemma 2** (`ai/ModelStorageManager.kt`, `data/TimelineModels.kt`, `litertlm-android:0.21.0` `EmbeddingEngine.computeEmbedding` / `computeEmbeddingBatch` with `EmbeddingOptions(normalize = true, outputSize = 256, visionTokensPerImage = resolvedVisionTokens)`):
    - Indexing requires all 3 models (`checkRequiredModels`): **Parakeet TDT 0.6B v3** (`.tflite`), **Gemma 4 E4B** (`.litertlm`), and a **Text + Vision** (or **Text + Vision + Audio**) **EmbeddingGemma 2** (`.litertlm`) bundle (`440M` MT6993 NPU recommended, `440M` GPU/CPU, or `740M` GPU/CPU). Text-only EmbeddingGemma 2 (`270M`) bundles are rejected by `ModelStorageManager.validateSlot`, `checkRequiredModels`, and `TimelineIndexer`.
    - Vectors are truncated to **256 dimensions via MRL** and defensively L2-re-normalized in Float32 (3× smaller storage & scan RAM).
    - Text chunks use `title: <title> | text: <content>`; search queries use `task: search result | query: <query>`.
    - Skips initializing `visionBackend` (`requireVision = false`) during text-only search queries and non-visual indexing for faster startup. When indexing screenshots/photos, `LiteRtModelManager` inspects `ModelInfo.visionSignatureSelection()` / `maxVisionTokenBudget()` (e.g. `140` on 440M, `280` when supported) and embeds **both** Gemma 4's OCR text chunks (batched) AND the raw image pixels (`InputData.Image(jpegBytes)`, no task prefix) into the shared vector space, while Gemma 4 OCR receives ~1.3M px (~1680 px tall) images.
  - Deleted/trashed system screenshots are automatically pruned on `TimelineRepository.load()` (app open/resume & pre-index) via a single batched MediaStore check (`< 3 ms`, zero background polling); `ThumbnailLoader` evicts its 24 MB cache on `TRIM_MEMORY_UI_HIDDEN` and when `UsySnapApp` transitions to background (`startedActivityCount == 0`).
  - Indexing is strictly manual from the Timeline header, runs in **3 serialized single-model phases** (Parakeet TDT voice transcription → Gemma 4 extract with 1-item async image prefetch + Mind Space suggestions in a single warm session → EmbeddingGemma 2 embed) with an on-demand `specialUse` foreground notification in `:ai` (live progress + **Cancel** action using `ParakeetAsrEngine.cancel()` / `Conversation.cancelProcess()` for immediate interruption, removed automatically when done), recovers any interrupted `PROCESSING` rows on reload, and purges the entire AI index whenever any of the 3 model files changes. While indexing runs, AI search/chat controls are explicitly disabled/greyed out while instant `Text` filtering stays enabled.
  - **Gemma 4 E4B runtime optimizations** (`ai/LiteRtModelManager.kt`, `ai/TimelineIndexer.kt`, `ai/TimelineSearchEngine.kt`): automatically enables MTP speculative decoding (`SpeculativeDecodingConfig(SpeculativeDecodingMode.ADAPTIVE)`), keeps a **uniform `UNIFIED_MAX_TOKENS = 3072`** across every LLM invocation so OpenCL's on-disk compiled GPU shader cache is never invalidated by KV-cache shape changes (~6.6–8.4 s init vs ~43 s recompile), **never loads `audioBackend`** (voice transcription is handled exclusively by Parakeet TDT) and selectively skips `visionBackend` for text-only runs, gates `BenchmarkInfo` logging (`ExperimentalFlags.enableBenchmark`) strictly to `BuildConfig.DEBUG` (off in release builds), uses minified single-line JSON prompts & compact integer `[1]`/`[2]` citations, and reuses the live KV-cached `Conversation` for multi-turn Mind Space chat follow-ups without swapping back to EmbeddingGemma 2 (prompting the user to start a new chat once the 3,072-token context limit is reached).
  - Search supports instant zero-AI `Text` filtering (`SearchModePreference.TEXT_ONLY`), hybrid semantic+FTS5+temporal retrieval (`Auto` / `Semantic`), dedicated full-screen `Ask Gemma` Mind Space chats (`ui/MindChatActivity.kt`, unsaved by default, opt-in **Save** to `saved_chats`), and a `Standalone` Gemma 4 chat option (`SearchModePreference.STANDALONE_CHAT`, reusing `MindChatActivity` and `saved_chats` without timeline context, FTS5, or embeddings), plus searchable **Saved Chats** (`ui/SavedChatsActivity.kt`) with native ColorOS 17 cross-activity predictive back gesture progress, `adjustResize` + `WindowInsets.navigationBars.union(WindowInsets.ime)` keyboard docking, and instant `MSG_CANCEL_SEARCH` cancellation with a `Cancelling query…` state.
- **Snap Key Edge Recording Popup** (`snapkey/SnapRecordingOverlay.kt`):
  - Rendered via `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY` inside `SnapScreenshotService` (no `SYSTEM_ALERT_WINDOW` needed, works over lock screen).
  - Hardware-calibrated for the Find X9 Pro's physical left-edge Snap Key (476 dpi close-up photo measurement): **`22.36%` down from screen top**, **`45.5 dp` visible pill height** (`53.5 dp` window including `4 dp` top/bottom shadow padding) spanning the full physical Snap Key height (~`45.4 dp`), with user vertical fine-tune (`-48 dp`..`+48 dp`) and live preview in Settings.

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
adb install -r release/UsySnap-v1.4.0-7-release.apk

# Grant READ_LOGS once (requires ColorOS "Disable permission monitoring" / "Disable system optimisation")
adb shell pm grant uk.usyless.usysnap android.permission.READ_LOGS

# Launch app
adb shell am start -n uk.usyless.usysnap/.ui.MainActivity

# Inspect processes (confirm :ai is NOT running when idle)
adb shell ps -A | grep usysnap

# Inspect Snap Key system_server logcat output
adb logcat -d -v brief -v uid -b main,system --uid=1000 | grep -i -E "KEYLOG|ACTION_BUTTON"

# Inspect wake locks (should show zero UsySnap wake locks when idle)
adb shell dumpsys power | grep -i -E "usysnap|Wake Locks" -A 10
```

### GitHub Actions CI
- Workflow: `.github/workflows/ci-android.yml`
- Manually triggered (`workflow_dispatch`), intentionally **no Gradle caching**, Zulu JDK 25, installs `platform-tools`, `build-tools;37.0.0`, `platforms;android-37.2`, and `ndk;30.0.16248370`, runs `./gradlew testDebugUnitTest` and `./gradlew collectReleaseArtifacts`, verifies signing via `apksigner` (never falling back to debug signing), and uploads `apk-release` (when `RELEASE_*` secrets are configured) or `apk-release-unsigned` (`*-release-unsigned.apk`).
