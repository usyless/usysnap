package uk.usyless.usysnap.snapkey

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineRepository
import java.io.ByteArrayOutputStream

/**
 * Bounded, on-demand screenshot ingestor invoked ONLY immediately after a Snap Key single press
 * triggers [SnapScreenshotService.takeNativeScreenshot].
 *
 * Holds zero wake locks and registers zero persistent observers, keeping idle battery at 0.0%.
 * Specifically checks ColorOS's `DCIM/Screenshots` as well as standard `Pictures/Screenshots`.
 */
class ScreenshotCaptureTracker(
    private val context: Context,
    private val repository: TimelineRepository,
) {
    suspend fun captureTriggeredScreenshot(triggeredAtEpochMs: Long): TimelineItem? =
        withContext(Dispatchers.IO) {
            if (context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return@withContext null
            }

            // ColorOS writes the screenshot to DCIM/Screenshots within ~300ms-2500ms after the gesture.
            val retryDelaysMs = longArrayOf(400L, 450L, 600L, 800L, 1000L, 1200L, 1500L)
            for (waitMs in retryDelaysMs) {
                delay(waitMs)
                val match = findRecentScreenshot(triggeredAtEpochMs) ?: continue
                val thumbBytes = createThumbnailWebp(match.uri)
                val saved = repository.addScreenshot(
                    mediaUri = match.uri,
                    takenAtEpochMs = match.takenAtEpochMs,
                    fileSizeBytes = match.sizeBytes,
                    width = match.width,
                    height = match.height,
                    thumbnailBytes = thumbBytes,
                )
                if (saved != null) {
                    return@withContext saved
                }
            }
            null
        }

    private data class MediaMatch(
        val uri: Uri,
        val takenAtEpochMs: Long,
        val sizeBytes: Long,
        val width: Int,
        val height: Int,
    )

    private fun findRecentScreenshot(triggeredAtEpochMs: Long): MediaMatch? {
        val minEpochSec = ((triggeredAtEpochMs - 3_000L) / 1000L).coerceAtLeast(0L)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.IS_PENDING,
        )
        val selection = "${MediaStore.Images.Media.DATE_ADDED} >= ? AND ${MediaStore.Images.Media.IS_PENDING} = 0"
        val args = arrayOf(minEpochSec.toString())
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        return runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sortOrder,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                val bucketCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)

                while (cursor.moveToNext()) {
                    val relPath = cursor.getString(pathCol).orEmpty()
                    val bucket = cursor.getString(bucketCol).orEmpty()
                    val displayName = cursor.getString(nameCol).orEmpty()
                    val isScreenshot = relPath.contains("Screenshot", ignoreCase = true) ||
                        bucket.contains("Screenshot", ignoreCase = true) ||
                        displayName.contains("Screenshot", ignoreCase = true)
                    if (!isScreenshot) continue

                    val size = cursor.getLong(sizeCol)
                    if (size <= 0L) continue

                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val dateTaken = cursor.getLong(takenCol)
                    val dateAddedMs = cursor.getLong(addedCol) * 1000L
                    val timestamp = when {
                        dateTaken > 0L -> dateTaken
                        dateAddedMs > 0L -> dateAddedMs
                        else -> triggeredAtEpochMs
                    }
                    return@use MediaMatch(
                        uri = uri,
                        takenAtEpochMs = timestamp,
                        sizeBytes = size,
                        width = cursor.getInt(widthCol),
                        height = cursor.getInt(heightCol),
                    )
                }
                null
            }
        }.onFailure {
            Log.w(TAG, "Failed querying MediaStore for screenshot", it)
        }.getOrNull()
    }

    private fun createThumbnailWebp(uri: Uri): ByteArray? {
        return runCatching {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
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
            Log.w(TAG, "Failed creating screenshot thumbnail for $uri", it)
        }.getOrNull()
    }

    companion object {
        private const val TAG = "ScreenshotTracker"
        private const val MAX_THUMB_EDGE_PX = 720
    }
}
