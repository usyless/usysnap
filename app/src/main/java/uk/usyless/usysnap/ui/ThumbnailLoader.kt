package uk.usyless.usysnap.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Lightweight bounded in-memory bitmap cache for Timeline & Gallery screenshot rendering.
 * Decodes scaled bitmaps off the main thread so large timelines stay smooth with minimal RAM.
 */
object ThumbnailLoader {

    private const val MAX_CACHE_KB = 24 * 1024 // 24 MB cap

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    suspend fun loadThumbnail(
        context: Context,
        cacheKey: String,
        thumbFile: File?,
        mediaUri: String?,
        maxEdgePx: Int = 540,
    ): ImageBitmap? {
        val key = "$cacheKey@$maxEdgePx"
        cache.get(key)?.let { return it.asImageBitmap() }

        return withContext(Dispatchers.IO) {
            val bitmap = decodeScaled(context, thumbFile, mediaUri, maxEdgePx) ?: return@withContext null
            cache.put(key, bitmap)
            bitmap.asImageBitmap()
        }
    }

    suspend fun loadFullImage(
        context: Context,
        localImageFile: File? = null,
        mediaUri: String?,
        fallbackThumbFile: File?,
        maxEdgePx: Int = 1800,
    ): ImageBitmap? = withContext(Dispatchers.IO) {
        if (localImageFile != null && localImageFile.exists()) {
            decodeScaled(
                context = context,
                thumbFile = localImageFile,
                mediaUri = null,
                maxEdgePx = maxEdgePx,
            )?.asImageBitmap()?.let { return@withContext it }
        }
        decodeScaled(
            context = context,
            thumbFile = null,
            mediaUri = mediaUri,
            maxEdgePx = maxEdgePx,
        )?.asImageBitmap() ?: decodeScaled(
            context = context,
            thumbFile = fallbackThumbFile,
            mediaUri = null,
            maxEdgePx = maxEdgePx,
        )?.asImageBitmap()
    }

    fun evict(cacheKey: String) {
        cache.snapshot().keys
            .filter { it.startsWith("$cacheKey@") }
            .forEach { cache.remove(it) }
    }

    /**
     * Releases all cached bitmaps (called when the UI moves to background so the always-on
     * Snap Key listener process stays lean in RAM).
     */
    fun clearAll() {
        cache.evictAll()
    }

    private fun decodeScaled(
        context: Context,
        thumbFile: File?,
        mediaUri: String?,
        maxEdgePx: Int,
    ): Bitmap? {
        val source = when {
            thumbFile != null && thumbFile.exists() -> runCatching {
                ImageDecoder.createSource(thumbFile)
            }.getOrNull()

            !mediaUri.isNullOrBlank() -> runCatching {
                ImageDecoder.createSource(context.contentResolver, Uri.parse(mediaUri))
            }.getOrNull()

            else -> null
        } ?: return null

        return runCatching {
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val longest = maxOf(w, h)
                if (longest > maxEdgePx) {
                    val scale = maxEdgePx.toFloat() / longest.toFloat()
                    decoder.setTargetSize(
                        (w * scale).toInt().coerceAtLeast(1),
                        (h * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
        }.getOrNull()
    }
}
