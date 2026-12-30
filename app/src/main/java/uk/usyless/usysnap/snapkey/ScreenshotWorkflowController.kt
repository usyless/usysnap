package uk.usyless.usysnap.snapkey

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uk.usyless.usysnap.data.SettingsRepository
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineRepository
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

data class SavedScreenshot(
    val uri: Uri,
    val takenAtEpochMs: Long,
    val fileSizeBytes: Long,
    val width: Int,
    val height: Int,
)

private class EncodedScreenshot(
    val pngBytes: ByteArray,
    val takenAtEpochMs: Long,
    val width: Int,
    val height: Int,
)

/**
 * End-to-end lossless PNG screenshot workflow powered by [SnapScreenshotService.captureLosslessScreenshot]:
 * 1. Captures a full-resolution screen bitmap via `AccessibilityService.takeScreenshot()` (zero
 *    event subscriptions, zero window-content scraping, zero focus steal).
 * 2. Immediately animates a ColorOS 17–matched flash + bottom-left floating preview via
 *    `TYPE_ACCESSIBILITY_OVERLAY` (zero `SYSTEM_ALERT_WINDOW` permission required) while encoding
 *    the lossless PNG in the background.
 * 3. Destination routing:
 *    - If the user taps **Store in Timeline**, the lossless PNG is saved privately inside UsySnap's
 *      internal Timeline storage (`files/photos/`) ONLY by default (nothing written to
 *      `Pictures/Screenshots/`), or also saved to `Pictures/Screenshots/` when the Settings toggle
 *      `alsoSaveTimelineScreenshotsToGallery` is enabled.
 *    - Otherwise (preview auto-dismisses, user taps outside/swipes left, takes another screenshot,
 *      or taps **Share** / preview to edit without storing in Timeline), the lossless PNG is saved
 *      to system `Pictures/Screenshots/` via MediaStore.
 */
class ScreenshotWorkflowController(
    private val context: Context,
    private val timelineRepository: TimelineRepository,
    private val settingsRepository: SettingsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var previewOverlay: ScreenshotPreviewOverlay? = null

    @Volatile
    private var launcherContext: Context? = null

    @Volatile
    private var statusCallback: ((String) -> Unit)? = null

    fun attachPreviewOverlay(
        overlay: ScreenshotPreviewOverlay,
        launcherContext: Context,
    ) {
        this.previewOverlay = overlay
        this.launcherContext = launcherContext
    }

    fun detachPreviewOverlay() {
        this.previewOverlay = null
        this.launcherContext = null
    }

    fun setStatusCallback(callback: ((String) -> Unit)?) {
        statusCallback = callback
    }

    /**
     * Dismisses any currently visible screenshot preview (so back-to-back captures never
     * include our own overlay), then captures a lossless screen bitmap via [SnapScreenshotService].
     */
    suspend fun triggerScreenshot(): Boolean {
        if (!SnapScreenshotService.isConnected) {
            return false
        }
        val wasVisible = previewOverlay?.dismissImmediately() == true
        if (wasVisible) {
            // Give SurfaceFlinger ~2 frames to clear the old preview window before capturing.
            delay(40L)
        }
        return SnapScreenshotService.captureLosslessScreenshot { bitmap, errorCode ->
            onScreenshotCaptured(
                bitmap = bitmap,
                takenAtEpochMs = System.currentTimeMillis(),
                errorCode = errorCode,
            )
        }
    }

    private fun onScreenshotCaptured(
        bitmap: Bitmap?,
        takenAtEpochMs: Long,
        errorCode: Int?,
    ) {
        if (bitmap == null) {
            val msg = when (errorCode) {
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
                    "Wait a moment between screenshots"
                AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
                    "Screenshot blocked on protected screen"
                else -> "Screenshot capture failed"
            }
            statusCallback?.invoke(msg)
            showToast(msg)
            return
        }

        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            bitmap.recycle()
            showToast("Screenshot capture returned empty image")
            return
        }

        // Create a compact preview copy immediately for smooth 120Hz animation (~4x smaller RAM).
        val previewBitmap = createPreviewBitmap(bitmap)
        val encodedDeferred = CompletableDeferred<EncodedScreenshot?>()

        // Subtle tactile confirmation if haptics are enabled.
        scope.launch {
            if (settingsRepository.current().hapticsEnabled) {
                vibrateCaptureTick()
            }
        }

        // Encode lossless PNG bytes in the background while the preview animation runs.
        // We intentionally defer committing to MediaStore until we know whether the user chose
        // "Store in Timeline" (private Timeline-only storage) vs letting it save to Pictures/Screenshots/.
        scope.launch {
            val encoded = try {
                encodePngBytes(bitmap, takenAtEpochMs)
            } finally {
                bitmap.recycle()
            }
            encodedDeferred.complete(encoded)
        }

        val destinationMutex = Mutex()
        val storeRequested = AtomicBoolean(false)
        val overlayDismissed = AtomicBoolean(false)
        var committed = false
        var storedTimelineItem: TimelineItem? = null
        var savedSystemUri: Uri? = null

        suspend fun storeInTimelineLocked(): Boolean {
            if (storedTimelineItem != null) return true
            val encoded = encodedDeferred.await() ?: return false
            val thumbBytes = createThumbnailWebp(encoded.pngBytes)
            val added = timelineRepository.addInternalScreenshot(
                pngBytes = encoded.pngBytes,
                takenAtEpochMs = encoded.takenAtEpochMs,
                width = encoded.width,
                height = encoded.height,
                thumbnailBytes = thumbBytes,
            ) ?: return false
            storedTimelineItem = added
            committed = true
            val alsoSaveToGallery =
                settingsRepository.current().alsoSaveTimelineScreenshotsToGallery
            if (alsoSaveToGallery && savedSystemUri == null) {
                val saved = savePngBytesToScreenshots(encoded)
                if (saved != null) {
                    savedSystemUri = saved.uri
                    statusCallback?.invoke("Saved screenshot to Timeline & Gallery")
                } else {
                    statusCallback?.invoke("Stored in Timeline (Gallery save failed)")
                }
            } else if (savedSystemUri != null) {
                statusCallback?.invoke("Saved screenshot to Timeline & Gallery")
            } else {
                statusCallback?.invoke("Stored screenshot in Timeline only")
            }
            return true
        }

        suspend fun commitToSystemScreenshotsIfUnclaimed(): Uri? = destinationMutex.withLock {
            // If the user tapped "Store in Timeline" before this Share/Edit coroutine entered the
            // mutex, complete the Timeline store first so we share the Timeline item without
            // racing ahead to write an unwanted copy to Pictures/Screenshots/.
            if (storeRequested.get() && storedTimelineItem == null) {
                storeInTimelineLocked()
            }
            savedSystemUri?.let { return@withLock it }
            storedTimelineItem?.let { item ->
                return@withLock timelineRepository.shareUriFor(item)
            }
            committed = true
            val encoded = encodedDeferred.await()
            if (encoded == null) {
                statusCallback?.invoke("Failed to encode PNG screenshot")
                showToast("Failed to save screenshot")
                return@withLock null
            }
            val saved = savePngBytesToScreenshots(encoded)
            if (saved != null) {
                savedSystemUri = saved.uri
                statusCallback?.invoke("Saved lossless PNG screenshot")
                saved.uri
            } else {
                statusCallback?.invoke("Failed to save PNG screenshot")
                showToast("Failed to save screenshot")
                null
            }
        }

        val overlay = previewOverlay
        if (overlay != null) {
            overlay.show(
                previewBitmap = previewBitmap,
                fullScreenWidth = width,
                fullScreenHeight = height,
                onTapPreview = {
                    scope.launch {
                        val uri = commitToSystemScreenshotsIfUnclaimed() ?: return@launch
                        openInEditorOrGallery(uri)
                    }
                },
                onTapStoreInTimeline = { onResult ->
                    // Mark synchronously on the main thread so an immediate dismiss, Share, or
                    // Preview tap can never race ahead and write an unwanted copy to Gallery.
                    storeRequested.set(true)
                    scope.launch {
                        val ok = destinationMutex.withLock {
                            val stored = storeInTimelineLocked()
                            if (!stored) {
                                storeRequested.set(false)
                                // If the overlay already dismissed while storing failed, fall back
                                // to saving to Gallery so the screenshot is never silently lost.
                                if (overlayDismissed.get() && !committed && savedSystemUri == null) {
                                    committed = true
                                    val encoded = encodedDeferred.await()
                                    val saved = encoded?.let { savePngBytesToScreenshots(it) }
                                    if (saved != null) {
                                        savedSystemUri = saved.uri
                                        statusCallback?.invoke("Timeline store failed; saved to Gallery")
                                        showToast("Saved screenshot to Gallery")
                                    } else {
                                        statusCallback?.invoke("Failed to save PNG screenshot")
                                        showToast("Failed to save screenshot")
                                    }
                                }
                            }
                            stored
                        }
                        mainHandler.post { onResult(ok) }
                    }
                },
                onTapShare = {
                    scope.launch {
                        val uri = commitToSystemScreenshotsIfUnclaimed() ?: return@launch
                        shareScreenshot(uri)
                    }
                },
                onDismissed = {
                    overlayDismissed.set(true)
                    scope.launch {
                        if (storeRequested.get()) return@launch
                        destinationMutex.withLock {
                            if (committed || storeRequested.get() || storedTimelineItem != null) {
                                return@withLock
                            }
                            committed = true
                            val encoded = encodedDeferred.await() ?: return@withLock
                            val saved = savePngBytesToScreenshots(encoded)
                            if (saved != null) {
                                savedSystemUri = saved.uri
                                statusCallback?.invoke("Saved lossless PNG screenshot")
                            } else {
                                statusCallback?.invoke("Failed to save PNG screenshot")
                                showToast("Failed to save screenshot")
                            }
                        }
                    }
                },
            )
        } else {
            previewBitmap.recycle()
            scope.launch {
                commitToSystemScreenshotsIfUnclaimed()
            }
        }
    }

    private fun createPreviewBitmap(source: Bitmap): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= MAX_PREVIEW_EDGE_PX) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }
        val scale = MAX_PREVIEW_EDGE_PX.toFloat() / longest.toFloat()
        val dstW = (source.width * scale).roundToInt().coerceAtLeast(1)
        val dstH = (source.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, dstW, dstH, true)
    }

    private fun encodePngBytes(bitmap: Bitmap, takenAtEpochMs: Long): EncodedScreenshot? {
        return runCatching {
            val outBytes = ByteArrayOutputStream(512 * 1024)
            val compressed = bitmap.compress(Bitmap.CompressFormat.PNG, 100, outBytes)
            if (!compressed) {
                throw IllegalStateException("Bitmap.compress(PNG) returned false")
            }
            EncodedScreenshot(
                pngBytes = outBytes.toByteArray(),
                takenAtEpochMs = takenAtEpochMs,
                width = bitmap.width,
                height = bitmap.height,
            )
        }.onFailure { err ->
            Log.e(TAG, "Failed encoding PNG screenshot", err)
        }.getOrNull()
    }

    private fun savePngBytesToScreenshots(encoded: EncodedScreenshot): SavedScreenshot? {
        val stamp = FILE_STAMP_FORMAT.format(
            Instant.ofEpochMilli(encoded.takenAtEpochMs).atZone(ZoneId.systemDefault()),
        )
        val displayName = "Screenshot_$stamp.png"
        val relativePath = "${Environment.DIRECTORY_PICTURES}/Screenshots"
        val resolver = context.contentResolver

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, MIME_PNG)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.DATE_TAKEN, encoded.takenAtEpochMs)
            put(MediaStore.Images.Media.WIDTH, encoded.width)
            put(MediaStore.Images.Media.HEIGHT, encoded.height)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = runCatching {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }.onFailure {
            Log.e(TAG, "MediaStore insert failed for $displayName", it)
        }.getOrNull() ?: return null

        val writtenSize = runCatching {
            resolver.openOutputStream(uri)?.use { stream ->
                stream.write(encoded.pngBytes)
                stream.flush()
            } ?: throw IllegalStateException("openOutputStream returned null for $uri")
            encoded.pngBytes.size.toLong()
        }.onFailure { err ->
            Log.e(TAG, "Failed writing PNG screenshot to $uri", err)
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {}
        }.getOrNull() ?: return null

        val finalizeValues = ContentValues().apply {
            put(MediaStore.Images.Media.IS_PENDING, 0)
            put(MediaStore.Images.Media.SIZE, writtenSize)
        }
        try {
            resolver.update(uri, finalizeValues, null, null)
        } catch (_: Exception) {}

        return SavedScreenshot(
            uri = uri,
            takenAtEpochMs = encoded.takenAtEpochMs,
            fileSizeBytes = writtenSize,
            width = encoded.width,
            height = encoded.height,
        )
    }

    private suspend fun openInEditorOrGallery(uri: Uri) = withContext(Dispatchers.Main) {
        val launchCtx = launcherContext ?: SnapScreenshotService.serviceContextOrNull() ?: context
        val candidates = listOf(
            // 1. Direct ColorOS Photos Editor (verified exported=true on Find X9 Pro ColorOS 17)
            Intent(Intent.ACTION_EDIT).apply {
                setDataAndType(uri, MIME_PNG)
                setPackage(COLOROS_GALLERY_PACKAGE)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            },
            // 2. Generic system image editor fallback
            Intent(Intent.ACTION_EDIT).apply {
                setDataAndType(uri, MIME_PNG)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            },
            // 3. Direct ColorOS Photos viewer fallback
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, MIME_PNG)
                setPackage(COLOROS_GALLERY_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            // 4. Generic image viewer fallback
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, MIME_PNG)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
        )
        for (intent in candidates) {
            val launched = runCatching {
                launchCtx.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return@withContext
        }
        showToast("Could not open screenshot editor or gallery")
    }

    private suspend fun shareScreenshot(uri: Uri) = withContext(Dispatchers.Main) {
        val launchCtx = launcherContext ?: SnapScreenshotService.serviceContextOrNull() ?: context
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = MIME_PNG
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, "Screenshot")
            clipData = ClipData.newUri(context.contentResolver, "Screenshot", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "Share screenshot").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            launchCtx.startActivity(chooser)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch share chooser", e)
        }
    }

    private fun createThumbnailWebp(pngBytes: ByteArray): ByteArray? {
        return runCatching {
            val source = ImageDecoder.createSource(ByteBuffer.wrap(pngBytes))
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val longest = maxOf(w, h)
                if (longest > MAX_THUMB_EDGE_PX) {
                    val scale = MAX_THUMB_EDGE_PX.toFloat() / longest.toFloat()
                    decoder.setTargetSize(
                        (w * scale).toInt().coerceAtLeast(1),
                        (h * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
            try {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, out)
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }.onFailure {
            Log.w(TAG, "Failed creating screenshot thumbnail", it)
        }.getOrNull()
    }

    private fun vibrateCaptureTick() {
        try {
            val vm = context.getSystemService(VibratorManager::class.java) ?: return
            vm.defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        } catch (_: Exception) {}
    }

    private fun showToast(text: String) {
        mainHandler.post {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val TAG = "ScreenshotWorkflow"
        private const val MIME_PNG = "image/png"
        private const val COLOROS_GALLERY_PACKAGE = "com.coloros.gallery3d"
        private const val MAX_PREVIEW_EDGE_PX = 1080
        private const val MAX_THUMB_EDGE_PX = 720
        private val FILE_STAMP_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss-SS")
    }
}
