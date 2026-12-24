package uk.usyless.usysnap.ai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.ModelType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

enum class ModelSlot(val prefix: String, val label: String) {
    GEMMA_LLM("gemma4", "Gemma 4 E4B"),
    EMBEDDING("embeddinggemma2", "EmbeddingGemma 2"),
}

data class ModelDownloadOption(
    val title: String,
    val subtitle: String,
    val url: String,
)

data class InspectedModelInfo(
    val file: File,
    val displayName: String,
    val fileSizeBytes: Long,
    val signature: String,
    val modelType: ModelType,
    val supportsText: Boolean,
    val supportsVision: Boolean,
    val supportsAudio: Boolean,
    val embeddingDimension: Int?,
    val textBackends: List<BackendType>,
    val error: String? = null,
) {
    val modalitiesSummary: String
        get() = buildList {
            if (supportsText) add("Text")
            if (supportsVision) add("Vision")
            if (supportsAudio) add("Audio")
        }.joinToString(" · ").ifEmpty { "Unknown" }
}

/**
 * Manages user-supplied `.litertlm` model files without any network permissions.
 *
 * Users download models directly from Hugging Face via their browser and either pick them
 * through the Android file picker (copied atomically into app-private `models/`) or drop them
 * directly into `Android/data/uk.usyless.usysnap/files/models/`.
 */
class ModelStorageManager(private val context: Context) {

    val modelsDir: File
        get() {
            val base = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
            return base.apply { mkdirs() }
        }

    fun externalModelsPathHint(): String = modelsDir.absolutePath

    suspend fun scanAvailableModels(): List<File> = withContext(Dispatchers.IO) {
        modelsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".litertlm", ignoreCase = true) && it.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    /**
     * Copies a user-picked `.litertlm` URI into a staging file inside [modelsDir] using pure
     * Java I/O (zero native LiteRT-LM libraries loaded in the main process).
     * Returns `(stagedFile, cleanDisplayName)`.
     */
    suspend fun copyModelUriToStaging(
        uri: Uri,
        slot: ModelSlot,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<Pair<File, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val (rawName, expectedSize) = queryDisplayNameAndSize(uri)
            val safeBase = sanitizeFileName(rawName ?: "${slot.prefix}_model.litertlm")
            val finalName = if (safeBase.endsWith(".litertlm", ignoreCase = true)) {
                safeBase
            } else {
                "$safeBase.litertlm"
            }

            val tmpFile = File(modelsDir, "${slot.prefix}__importing.tmp")

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var copied = 0L
                    var lastReport = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (copied - lastReport >= 4L * 1024L * 1024L || copied == expectedSize) {
                            lastReport = copied
                            onProgress(copied, expectedSize)
                        }
                    }
                    output.flush()
                    onProgress(copied, expectedSize.coerceAtLeast(copied))
                }
            } ?: error("Could not open selected file.")

            tmpFile to finalName
        }
    }

    /**
     * Finalizes a validated staged `.litertlm` file into its permanent slot, removing any older
     * imported model for that same slot.
     */
    suspend fun finalizeStagedModel(
        stagedFile: File,
        finalDisplayName: String,
        slot: ModelSlot,
        inspected: InspectedModelInfo,
    ): Result<InspectedModelInfo> = withContext(Dispatchers.IO) {
        runCatching {
            validateSlot(slot, inspected)?.let { validationError ->
                stagedFile.delete()
                error(validationError)
            }

            val targetFile = File(modelsDir, "${slot.prefix}__$finalDisplayName")
            modelsDir.listFiles()?.forEach { existing ->
                if (existing.isFile &&
                    existing != stagedFile &&
                    existing.name.startsWith("${slot.prefix}__")
                ) {
                    existing.delete()
                }
            }

            if (targetFile.exists()) targetFile.delete()
            check(stagedFile.renameTo(targetFile)) { "Failed to finalize model file." }

            inspected.copy(
                file = targetFile,
                displayName = finalDisplayName,
                signature = computeFastSignature(targetFile),
            )
        }
    }

    fun validateForSlot(slot: ModelSlot, info: InspectedModelInfo): String? = validateSlot(slot, info)

    suspend fun inspectModelPath(path: String?): InspectedModelInfo? = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) return@withContext null
        val file = File(path)
        if (!file.exists() || !file.isFile) return@withContext null
        val cleanName = file.name
            .removePrefix("${ModelSlot.GEMMA_LLM.prefix}__")
            .removePrefix("${ModelSlot.EMBEDDING.prefix}__")
        inspectModelFileInternal(file, displayNameOverride = cleanName)
    }

    private fun validateSlot(slot: ModelSlot, info: InspectedModelInfo): String? {
        if (info.error != null) return "Invalid .litertlm model: ${info.error}"
        return when (slot) {
            ModelSlot.GEMMA_LLM -> {
                if (info.modelType != ModelType.LLM) {
                    "Selected file is ${info.modelType.name}, not a Gemma LLM (.litertlm)."
                } else {
                    null
                }
            }

            ModelSlot.EMBEDDING -> {
                if (info.modelType != ModelType.EMBEDDING) {
                    "Selected file is ${info.modelType.name}, not an EmbeddingGemma (.litertlm) model."
                } else {
                    null
                }
            }
        }
    }

    private fun inspectModelFileInternal(
        file: File,
        displayNameOverride: String,
    ): InspectedModelInfo {
        val size = file.length()
        val sig = computeFastSignature(file)
        return try {
            ModelInfo.from(file.absolutePath).use { info ->
                val modalities = info.inputModalities()
                val textBackends = runCatching { info.supportedBackends(Modality.TEXT) }
                    .getOrDefault(emptyList())
                val dim = (info as? ModelInfo.Embedding)?.dimension()
                InspectedModelInfo(
                    file = file,
                    displayName = displayNameOverride,
                    fileSizeBytes = size,
                    signature = sig,
                    modelType = info.modelType,
                    supportsText = modalities.text,
                    supportsVision = modalities.vision,
                    supportsAudio = modalities.audio,
                    embeddingDimension = dim,
                    textBackends = textBackends,
                )
            }
        } catch (e: Throwable) {
            InspectedModelInfo(
                file = file,
                displayName = displayNameOverride,
                fileSizeBytes = size,
                signature = sig,
                modelType = ModelType.UNKNOWN,
                supportsText = false,
                supportsVision = false,
                supportsAudio = false,
                embeddingDimension = null,
                textBackends = emptyList(),
                error = e.message ?: e.javaClass.simpleName,
            )
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String?, Long> {
        var name: String? = null
        var size = -1L
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {}
        return name to size
    }

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80).ifEmpty { "model.litertlm" }

    private fun computeFastSignature(file: File): String {
        val len = file.length()
        val md = MessageDigest.getInstance("SHA-256")
        md.update(len.toString().toByteArray())
        val sampleSize = 64 * 1024
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(sampleSize)
            val headRead = raf.read(buf, 0, minOf(sampleSize.toLong(), len).toInt())
            if (headRead > 0) md.update(buf, 0, headRead)
            if (len > sampleSize) {
                raf.seek(len - sampleSize)
                val tailRead = raf.read(buf, 0, sampleSize)
                if (tailRead > 0) md.update(buf, 0, tailRead)
            }
        }
        return md.digest().take(12).joinToString("") { "%02x".format(it) }
    }

    companion object {
        val GEMMA_DOWNLOAD_LINKS: List<ModelDownloadOption> = listOf(
            ModelDownloadOption(
                title = "Gemma 4 E4B (LiteRT-LM)",
                subtitle = "Multimodal audio + vision + text (~3.65 GB, GPU/CPU)",
                url = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm",
            ),
        )

        val EMBEDDING_DOWNLOAD_LINKS: List<ModelDownloadOption> = listOf(
            ModelDownloadOption(
                title = "EmbeddingGemma 2 Text 270M (Recommended)",
                subtitle = "Fastest & lightest text embeddings (~230 MB, GPU/CPU)",
                url = "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm",
            ),
            ModelDownloadOption(
                title = "EmbeddingGemma 2 Text + Vision 440M",
                subtitle = "Multimodal text & screenshot embeddings (~517 MB)",
                url = "https://huggingface.co/litert-community/embeddinggemma-2-text-vision-440m-litert-lm",
            ),
            ModelDownloadOption(
                title = "EmbeddingGemma 2 Multimodal 740M",
                subtitle = "Full multimodal unified vector space (~614 MB)",
                url = "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm",
            ),
        )
    }
}
