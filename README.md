# UsySnap

> [!IMPORTANT]
> **Notice: This entire application, architecture, and codebase is 100% AI-generated.**

A dedicated, Android 17–only, Material 3 Expressive utility for the **OPPO Find X9 Pro** that remaps the hardware **Snap Key** and turns your voice notes, screenshots, imported gallery photos, and written text notes into a **100% offline, on-device Mind Timeline** powered by **LiteRT / LiteRT-LM**, **Parakeet TDT 0.6B v3**, **Gemma 4 E4B**, and **EmbeddingGemma 2** — with zero `INTERNET` permission and zero idle battery drain.

### Snap Key Actions
- **Single press** (screen on only, including lock screen) → Captures a **lossless full-resolution PNG screenshot** via `AccessibilityService.takeScreenshot()` and displays a ColorOS 17–matched floating bottom-left preview (**Store in Timeline** saves privately inside UsySnap's Timeline only by default — with an optional Settings toggle to also save to `Pictures/Screenshots/`; otherwise dismissing, tapping to open **ColorOS Photo Editor**, or tapping **Share** saves the lossless PNG to `Pictures/Screenshots/`; 4.5 s timeout, tap outside or swipe left to dismiss).
- **Double press** → Toggles the **rear flashlight** (works with the screen off, zero extra permissions).
- **Triple press** → Toggles **hands-free voice recording** (press once to stop & save immediately).
- **Press & hold** → Records a high-quality voice note (**AAC M4A** or lossless **WAV**) using Android's `AudioRecord` API while the button is held, displays a live animated recording pill physically next to the left-edge Snap Key, and saves automatically when you release.

Inspired by the logcat mechanism in [snapkey-mapper](https://github.com/Damien-llado/snapkey-mapper), pared down to a "lite" PC-granted setup with **no `INTERNET` permission**, no wireless debugging stack, and a log reader tuned specifically for the OPPO Find X9 Pro.

## Screenshots

<table>
  <tr>
    <td align="center"><b>Snap Key</b></td>
    <td align="center"><b>Mind Timeline</b></td>
    <td align="center"><b>Settings</b></td>
  </tr>
  <tr>
    <td align="center"><img src="assets/snap-key.png" alt="Snap Key screen" width="260" /></td>
    <td align="center"><img src="assets/mind-timeline.png" alt="Mind Timeline screen" width="260" /></td>
    <td align="center"><img src="assets/settings.png" alt="Settings screen" width="260" /></td>
  </tr>
</table>

---

## Key Features & Architecture

### 1. Offline Mind Timeline & Gallery (LiteRT + Parakeet TDT 0.6B v3 + Gemma 4 E4B + EmbeddingGemma 2)
- **User-supplied `.tflite` & `.litertlm` models (3 required)**: UsySnap has no network permissions; **Settings → On-Device AI Models** provides 1-tap direct download links (opening your browser) plus Hugging Face repo links, lets you import via the system picker with an optional **Delete original after import** toggle, or drop files zero-copy into `Android/data/uk.usyless.usysnap/files/models/`. Indexing requires all three models: **Parakeet TDT 0.6B v3** (`.tflite`), **Gemma 4 E4B** (`.litertlm`), and a **Text + Vision** (or **Text + Vision + Audio**) **EmbeddingGemma 2** (`.litertlm`) bundle.
- **Parakeet TDT 0.6B v3 voice transcription (LiteRT NPU)**:
  - Dedicated multilingual ASR supporting **25 European languages** with automatic language detection, punctuation, and capitalization — running via LiteRT `CompiledModel` on the Find X9 Pro's **MediaTek Dimensity 9500 (MT6993) NPU** by default (with CPU/GPU fallback).
  - Voice notes (WAV 32f/24/16-bit or AAC M4A) are decoded in 32-bit float with 6th-order Butterworth anti-aliased resampling to 16 kHz mono, passed through an adaptive pre-transcription speech clarity DSP chain (DC removal + 85 Hz high-pass filter, gentle Wiener stationary noise reduction, adaptive de-muffle 3.1 kHz vocal clarity EQ + 260 Hz mud trim, soft-knee dynamic range leveling, -18 dBFS active-speech RMS normalization, smooth soft peak limiting, and silence trimming / long-pause compaction), converted via a pure-Kotlin 128-bin Slaney log-mel front end, decoded in 5-second overlapping windows (2 s overlap) with stateful `encode` → `decode` → `decode_1` execution, detokenized with a 54 KB bundled vocabulary asset (zero native tokenizer bloat), and stitched with timestamp-aligned Levenshtein token merging.
- **Gemma 4 E4B multimodal indexing & GPU acceleration**:
  - Automatically enables **MTP speculative decoding (`ADAPTIVE`)** when supported by the `.litertlm` bundle, selectively loads only the vision sub-model when analyzing images (never loading its audio encoder, since Parakeet handles transcription; text-only **Insights** and **Mind Space Chat** skip vision too), keeps a uniform **3072-token KV budget** across all runs so LiteRT-LM's OpenCL GPU delegate always hits the same compiled shader cache, overlaps CPU image decoding with GPU inference via 1-item async prefetch, and generates Mind Space suggestions in the same warm Gemma 4 session as extraction before unloading.
  - Voice transcripts produced by Parakeet TDT are analyzed by Gemma 4 for structured title, summary, tags, action items, dates/times, locations, and ideas.
  - Screenshots and **imported gallery photos** (multi-selected via Android's zero-permission Photo Picker into app-owned storage) are scaled to a ~1.3M pixel OCR budget (preserving Find X9 Pro's tall aspect ratio) and analyzed with Gemma 4 vision for OCR text, visual context, summary, tags, dates/times, locations, and action items.
  - **Written text notes**: compose text messages directly from the Timeline header; Gemma 4 generates a concise title (if left blank), summary, tags, and extracted signals on index, and EmbeddingGemma 2 embeds them for semantic search (purging the AI index preserves your original written note text).
- **EmbeddingGemma 2 (Text + Vision required) with 256d MRL**:
  - Requires a **Text + Vision** (440M MT6993 NPU recommended, or 440M GPU/CPU) or **Text + Vision + Audio** (740M GPU/CPU) `.litertlm` bundle; text-only bundles (`270M`) are rejected during import, folder scan, and indexing.
  - Vectors are truncated from 768d to **256 dimensions via Matryoshka Representation Learning (MRL)** (`EmbeddingOptions(normalize = true, outputSize = 256)`) with float32 L2 re-normalization, cutting vector storage and search RAM by 3× with minimal quality loss.
  - Embeds **both** batched text chunks (`computeEmbeddingBatch` with `title: ... | text: ...` for transcripts, screenshot/photo OCR, and text notes) **and** raw screenshot/photo pixels (clamped to the model's compiled vision token signature limit, e.g. `140` on 440M or `280` when supported) into the shared vector space so visual concepts match text queries too, while skipping initializing the vision encoder (`visionBackend = null`) during text-only search queries and non-visual indexing for faster startup.
  - Changing or removing any of the 3 models automatically purges the AI index, embeddings, and suggestions to be recreated cleanly.
- **Manual-only indexing, gated reminders & post-index suggestions**:
  - Nothing runs AI inference in the background — indexing is toggled manually from the top of the **Timeline** tab (with an on-demand **Mind Timeline Indexing** foreground notification showing live progress across 3 serialized phases — Parakeet TDT → Gemma 4 → EmbeddingGemma 2 — and an instant **Cancel** button backed by `ParakeetAsrEngine.cancel()` / `Conversation.cancelProcess()`, removed automatically when finished).
  - The **Timeline** navigation badge shows the count of **unindexed** entries (hidden when everything is indexed).
  - **Periodic indexing reminders** (configurable in **Settings**, default every **4 hours** inside a **12:00–00:00** active hours gate): uses non-waking inexact `AlarmManager.RTC` windows with zero wake locks, skips scheduling during quiet hours, when any required model is missing, or when 0 items are unindexed, and checks `NotificationManager.activeNotifications` so it never re-sends a duplicate notification if one is already waiting in the shade.
  - While indexing runs, AI search and Mind Space chat controls are visibly disabled/greyed out so models never compete for RAM, while instant **Text** filtering remains available.
  - At the end of an indexing run, Gemma 4 incrementally extracts highlights from your newly indexed captures (in context-safe batches of 6, with no artificial 5-item cap) and **merges** them into **Mind Space Insights** without replacing existing active insights. Manual **Refresh** scans recent captures from the last 14 days for any missed highlights while deduplicating against existing active and hidden insights. Insights open in their own full-screen `InsightsActivity`, hiding an insight moves it to `HiddenInsightsActivity` so it stays suppressed on future runs, deleting a capture prunes its orphaned insights, and both active (max 50) and hidden (max 100) insights auto-expire after 30 days.
  - **1-Tap Google Calendar & Google Tasks scheduling**: timed cards in **Insights** and expanded timeline entries with extracted dates/times include direct **Calendar** (unified Android `CalendarContract.Events` `ACTION_INSERT` intent with offline natural-language date/time parsing, targeting Google Calendar when installed) and **Task** (Google Tasks `ACTION_CREATE_REMINDER` / share intent) buttons with zero extra calendar permissions.
- **Global Offline Backup (Export / Import)**:
  - **Settings → Global Data Export & Import** packages all timeline entries, voice recordings, imported photos, screenshots, thumbnails, AI transcripts/summaries/signals, binary embeddings, suggestions, saved chats, and app preferences into a single portable `.zip` archive (excluding multi-GB `.litertlm` / `.tflite` model weights) and restores cleanly via Android's Storage Access Framework.
- **Instant text search, time-aware smart search & multi-turn Mind Space chat**:
  - **Basic `Text` mode**: instant, zero-AI, zero-model local filtering across titles, summaries, transcripts/OCR, tags, and extracted signals (powered by SQLite FTS5 + substring match, works even during indexing).
  - **Smart AI search (`Auto` / `Semantic` / `Ask Gemma` / `Standalone`)**: automatically decides between **ranked hybrid results** (EmbeddingGemma 2 semantic similarity + bundled SQLite **FTS5** weighted `bm25()` + temporal window & recency weighting) and **multi-turn Gemma 4 Mind Space chats** (structured answers, key points, dates/times, locations, and clickable source captures — never calling into external apps), plus a **Standalone** option for direct multi-turn Gemma 4 chat with zero timeline context in the same chat activity.
  - **Multi-turn follow-ups & opt-in Saved Chats**: Mind Space chats and the searchable **Saved Chats** history run as dedicated full-screen Android 17 activities (`MindChatActivity` & `SavedChatsActivity`) for native, finger-tracked ColorOS 17 predictive back gesture progress, with a keyboard-docked follow-up bar and automatic bottom snapping. Follow-up turns reuse Gemma 4's warm KV-cached `Conversation` (augmented with instant FTS5 matches, avoiding model swaps), and when a chat reaches the 3,072-token context ceiling it cleanly prompts you to start a new chat instead of silently dropping earlier turns. Chats are **temporary/unsaved by default** with a 1-tap **Save** button.
  - **Instant query cancellation**: every running AI search or chat turn can be cancelled immediately with a **Stop → Cancelling query…** state backed by `Conversation.cancelProcess()`.
- **Scalable Timeline & Gallery UX**:
  - Date-grouped timeline list + 2-column gallery grid toggle backed by standalone bundled WAL-mode SQLite (`androidx.sqlite:sqlite-bundled`, `arm64-v8a` only) + **FTS5** + 256d binary Float32 vector chunks, incremental in-memory repository updates, off-main-thread day grouping, `LazyColumn` `contentType` recycling, and a bounded in-memory thumbnail cache that evicts automatically when the UI backgrounds.
  - **Draggable date scrollbar**: right-edge pixel-tracked fast-scroll thumb (smooth, non-jittery motion across variable-height cards) with a floating Material 3 Expressive date pill and haptic day-boundary ticks.
  - **Long-press multi-selection** for batch sharing or deletion.
  - Screenshot removal supports both **Remove from Timeline (Keep File)** and **Move File to Recycling Bin** (`MediaStore.createTrashRequest`), and screenshots deleted or trashed outside UsySnap are automatically pruned on app open/resume and before indexing via a single batched MediaStore check (< 3 ms, zero background polling).

### 2. Isolated `:ai` Process & Strict Memory Reclamation
- **Never loads multiple models at once & never runs queries in parallel**: All inference is serialized through a single mutex; Parakeet TDT 0.6B v3, Gemma 4 E4B, and EmbeddingGemma 2 are strictly mutually exclusive in RAM.
- **Separate `:ai` process (`AiWorkerService`)**: All LiteRT & LiteRT-LM native execution (`CompiledModel`, `liblitertlm_jni.so`, `libLiteRt.so`, OpenCL GPU & MediaTek NPU drivers) runs inside `android:process=":ai"`, completely isolated from the always-running Snap Key listener process.
- **Smart warm keep-alive + full OS reclamation**: After indexing completes, `:ai` shuts down immediately (~1.5 s). After search or Mind Space chat, `:ai` temporarily keeps the active model warm for up to **90 seconds** while the app stays in the foreground (shown as a clickable `(Warm) ×` pill in the header to unload manually anytime) so follow-up queries run without reloading weights, then automatically unloads and exits `:ai` on idle timeout or immediately when the app backgrounds / screen locks — letting Linux reclaim **100% of native C++, `mmap`, NPU, and Mali OpenCL GPU memory**.
- Hardware accelerator defaults to **GPU** for Gemma 4 (`libOpenCL.so` + `libvndksupport.so` declared via `<uses-native-library android:required="false"/>`), automatically switches to **NPU** by default for the recommended MT6993 NPU builds of **Parakeet TDT 0.6B v3** and **EmbeddingGemma 2**, and provides **NPU**, **GPU**, and **CPU** toggles in Settings.

### 3. OPPO Find X9 Pro–Specific Log Reader
UsySnap launches a strictly filtered native `logcat` stream:

```bash
logcat -v brief -v uid -T 1 -b main,system --uid=1000 -e KEYCODE_ACTION_BUTTON_CLICK
```

- `--uid=1000` filters at the `logd` level to `system_server` only (prevents third-party apps from spoofing key presses and eliminates app log spam).
- `-e KEYCODE_ACTION_BUTTON_CLICK` filters inside native `logcat` so the app stays asleep at `0.0%` CPU with zero wake locks until you physically press the Snap Key.

### 4. Minimal Permissions (No Internet, No Overlay, No Screen Reading)
- **`READ_LOGS`**: Granted once via ADB from your PC.
- **`RECORD_AUDIO`** & **`FOREGROUND_SERVICE_MICROPHONE`**: `AudioRecord` is only opened while actively recording, so the green microphone indicator only appears during recording.
- **`READ_MEDIA_IMAGES`** (optional): Only needed for pruning/trashing older ColorOS screenshots already stored in the Timeline; new UsySnap PNG screenshots are written directly to `MediaStore` and owned by UsySnap.
- **`AccessibilityService` (`SnapScreenshotService`)**: Configured with `canTakeScreenshot="true"`, `canRetrieveWindowContent="false"`, and zero subscribed event types (`0.0%` idle CPU). Used strictly for lossless PNG capture (`takeScreenshot()`), the ColorOS-style floating screenshot preview, and the hardware-aligned recording edge pill via `TYPE_ACCESSIBILITY_OVERLAY`.
- **No `INTERNET`**, no `SYSTEM_ALERT_WINDOW`, no `QUERY_ALL_PACKAGES`.

### 5. Studio-Grade `AudioRecord` Capture
Configurable inside **Settings**:
- **Input Source**: `UNPROCESSED`, `CAMCORDER`, `VOICE_PERFORMANCE`, `VOICE_RECOGNITION`, `MIC`, and `DEFAULT`.
- **Format**: Compressed **AAC-LC M4A** (`256` / `192` / `128 kbps`) or uncompressed lossless **WAV** (`32-bit IEEE Float`, `24-bit PCM`, `16-bit PCM`).
- **Sample Rate & Channels**: `48 kHz`, `96 kHz` (WAV), `44.1 kHz`, `16 kHz`; Mono or Stereo; selectable `AudioDeviceInfo` input capsule.
- **Built-in Player**: Native `.m4a` (`MediaPlayer`) and `.wav` (`AudioTrack`, including 32-bit Float) playback with interactive waveform scrubbing.

---

## First-Time Setup on OPPO Find X9 Pro (ColorOS 17 / Android 17)

The app detects missing permissions automatically on the **Snap Key** tab:

1. **Install the APK** (from GitHub Actions artifact or local build).
   - For sideloaded APKs, open **App Info → ⋮ (top right) → Allow restricted settings** so Android lets you enable the Accessibility Service.
2. **Grant `READ_LOGS` once from your PC**:
   - Enable **Developer options** (*Settings → About device → Version → tap Build number 7 times*) and turn on **USB debugging**.
   - On ColorOS, enable **Disable permission monitoring** (or **Disable system optimisation** — switch language to English temporarily if hidden; reboot once if toggled off and back on).
   - Connect via USB and run:
     ```bash
     adb shell pm grant uk.usyless.usysnap android.permission.READ_LOGS
     ```
3. **Enable Screenshot & Overlay Service** in **Accessibility → Downloaded apps → UsySnap Screenshot & Edge Pill**.
4. **Allow Microphone** when prompted in UsySnap (Photos for legacy ColorOS screenshots and Notifications are optional).
5. **Disable ColorOS's Native Snap Key Action** (*Settings → search "Snap Key" → None / No action*).
6. **Keep Alive on ColorOS**: Exempt UsySnap from battery optimization, allow background activity, and lock UsySnap in Recent Apps.
7. **Add AI Models (Optional, for Mind Timeline)**: In **Settings → On-Device AI Models**, download all three required models from Hugging Face — `parakeet_tdt_0.6b_v3_5s_f32_stateful_MediaTek_MT6993.tflite`, `gemma-4-E4B-it.litertlm`, and a Text + Vision `embeddinggemma-2` `.litertlm` bundle (e.g. `embeddinggemma-2-text-vision-440m_MT6993_FP16SAFE.litertlm`) — then pick them or push them into `Android/data/uk.usyless.usysnap/files/models/`.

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

# Build release APK into release/UsySnap-v1.4.0-7-release.apk
./gradlew collectReleaseArtifacts

# Check gradle/libs.versions.toml against latest Maven releases (Python 3.11+)
python3 scripts/check_dependencies.py
```

### GitHub Actions
Trigger **Actions → Android Release Build → Run workflow** manually to run unit tests and produce the release APK artifact (`apk-release`).

Optional repository secrets for signed releases (`RELEASE_KEYSTORE_FILE` as base64, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`); without them, CI outputs an unsigned release APK (`apk-release-unsigned`, `*-release-unsigned.apk`) rather than a debug-signed APK.

---

## License

MIT — see [LICENSE](LICENSE).
