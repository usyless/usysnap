package uk.usyless.usysnap.ai

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Modality
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.ModelType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

enum class ModelSlot(
    val prefix: String,
    val label: String,
    val fileExtension: String,
) {
    GEMMA_LLM("gemma4", "Gemma 4 E4B", ".litertlm"),
    EMBEDDING("embeddinggemma2", "EmbeddingGemma 2", ".litertlm"),
    PARAKEET_ASR("parakeet_asr", "Parakeet TDT 0.6B v3", ".tflite"),
}

data class ModelDownloadOption(
    val title: String,
    val subtitle: String,
    val url: String,
    val repoUrl: String,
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
    val isParakeetAsr: Boolean = false,
    val detailSummary: String? = null,
    val error: String? = null,
) {
    val modalitiesSummary: String
        get() = when {
            isParakeetAsr -> detailSummary ?: "Audio ASR · 25 Languages"
            else -> buildList {
                if (supportsText) add("Text")
                if (supportsVision) add("Vision")
                if (supportsAudio) add("Audio")
            }.joinToString(" · ").ifEmpty { "Unknown" }
        }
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
            ?.filter {
                it.isFile &&
                    it.length() > 0L &&
                    (it.name.endsWith(".litertlm", ignoreCase = true) ||
                        it.name.endsWith(".tflite", ignoreCase = true))
            }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    /**
     * Copies a user-picked `.litertlm` or `.tflite` URI into a staging file inside [modelsDir]
     * using pure Java I/O (zero native LiteRT libraries loaded in the main process).
     * Returns `(stagedFile, cleanDisplayName)`.
     */
    suspend fun copyModelUriToStaging(
        uri: Uri,
        slot: ModelSlot,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<Pair<File, String>> = withContext(Dispatchers.IO) {
        var tmpFile: File? = null
        try {
            val (rawName, expectedSize) = queryDisplayNameAndSize(uri)
            val ext = slot.fileExtension
            val safeBase = sanitizeFileName(rawName ?: "${slot.prefix}_model$ext", fallbackExt = ext)
            val finalName = if (safeBase.endsWith(ext, ignoreCase = true)) {
                safeBase
            } else {
                "$safeBase$ext"
            }

            val staging = File(modelsDir, "${slot.prefix}__importing.tmp$ext")
            tmpFile = staging

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(staging).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var copied = 0L
                    var lastReport = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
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

            Result.success(staging to finalName)
        } catch (ce: CancellationException) {
            tmpFile?.delete()
            throw ce
        } catch (t: Throwable) {
            tmpFile?.delete()
            Result.failure(t)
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

            val targetFile = swapStagedModelIntoSlot(
                modelsDir = modelsDir,
                stagedFile = stagedFile,
                slot = slot,
                finalDisplayName = finalDisplayName,
            )

            inspected.copy(
                file = targetFile,
                displayName = finalDisplayName,
                signature = computeFastSignature(targetFile),
            )
        }
    }

    fun validateForSlot(slot: ModelSlot, info: InspectedModelInfo): String? = validateSlot(slot, info)

    /**
     * Deletes the user-picked source document (e.g. from `Downloads/`) after a successful import
     * if the underlying document provider advertises [DocumentsContract.Document.FLAG_SUPPORTS_DELETE].
     */
    suspend fun deleteOriginalDocumentIfSupported(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        if (!DocumentsContract.isDocumentUri(context, uri)) return@withContext false
        val supportsDelete = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    (cursor.getInt(0) and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0
                } else {
                    false
                }
            } ?: false
        }.getOrDefault(false)

        if (!supportsDelete) return@withContext false
        runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        }.getOrDefault(false)
    }

    suspend fun inspectModelPath(path: String?): InspectedModelInfo? = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) return@withContext null
        val file = File(path)
        if (!file.exists() || !file.isFile) return@withContext null
        val cleanName = file.name
            .removePrefix("${ModelSlot.GEMMA_LLM.prefix}__")
            .removePrefix("${ModelSlot.EMBEDDING.prefix}__")
            .removePrefix("${ModelSlot.PARAKEET_ASR.prefix}__")
        if (file.name.endsWith(".tflite", ignoreCase = true)) {
            inspectParakeetTfliteFileInternal(file, displayNameOverride = cleanName)
        } else {
            inspectModelFileInternal(file, displayNameOverride = cleanName)
        }
    }

    private fun validateSlot(slot: ModelSlot, info: InspectedModelInfo): String? {
        if (info.error != null) {
            return if (slot == ModelSlot.PARAKEET_ASR) {
                "Invalid Parakeet TDT .tflite model: ${info.error}"
            } else {
                "Invalid .litertlm model: ${info.error}"
            }
        }
        return when (slot) {
            ModelSlot.GEMMA_LLM -> {
                when {
                    info.isParakeetAsr -> "Selected file is a .tflite ASR model, not a Gemma 4 LLM (.litertlm)."
                    info.modelType != ModelType.LLM ->
                        "Selected file is ${info.modelType.name}, not a Gemma LLM (.litertlm)."
                    else -> null
                }
            }

            ModelSlot.EMBEDDING -> {
                when {
                    info.isParakeetAsr -> "Selected file is a .tflite ASR model, not an EmbeddingGemma 2 (.litertlm) model."
                    info.modelType != ModelType.EMBEDDING ->
                        "Selected file is ${info.modelType.name}, not an EmbeddingGemma 2 (.litertlm) model."
                    !info.supportsText || !info.supportsVision ->
                        "EmbeddingGemma 2 must support Text + Vision (text-only models are not supported)."
                    else -> null
                }
            }

            ModelSlot.PARAKEET_ASR -> {
                if (!info.isParakeetAsr) {
                    "Selected file is not a valid Parakeet TDT 0.6B v3 (.tflite) model."
                } else {
                    null
                }
            }
        }
    }

    private fun inspectParakeetTfliteFileInternal(
        file: File,
        displayNameOverride: String,
    ): InspectedModelInfo {
        val size = file.length()
        val sig = computeFastSignature(file)
        val (ok, detailOrError) = ParakeetAsrEngine.inspectTfliteModel(context, file.absolutePath)
        val backends = if (prefersNpuBackend(displayNameOverride)) {
            listOf(BackendType.NPU, BackendType.CPU)
        } else {
            listOf(BackendType.CPU, BackendType.GPU)
        }
        return InspectedModelInfo(
            file = file,
            displayName = displayNameOverride,
            fileSizeBytes = size,
            signature = sig,
            modelType = ModelType.UNKNOWN,
            supportsText = false,
            supportsVision = false,
            supportsAudio = ok,
            embeddingDimension = null,
            textBackends = backends,
            isParakeetAsr = ok,
            detailSummary = if (ok) detailOrError else null,
            error = if (ok) null else (detailOrError ?: "Unsupported .tflite model"),
        )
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

    private fun sanitizeFileName(raw: String, fallbackExt: String = ".litertlm"): String =
        raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80).ifEmpty { "model$fallbackExt" }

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
                subtitle = "Vision + text · summaries, OCR & chat (~3.65 GB)",
                url = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm?download=true",
                repoUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm",
            ),
        )

        val EMBEDDING_DOWNLOAD_LINKS: List<ModelDownloadOption> = listOf(
            ModelDownloadOption(
                title = "EmbeddingGemma 2 Text + Vision 440M · MT6993 NPU (Recommended)",
                subtitle = "Dimensity 9500 NPU · Text + vision",
                url = "https://huggingface.co/usyless/embeddinggemma-2-mt6993-npu/resolve/main/embeddinggemma-2-text-vision-440m_MT6993_FP16SAFE.litertlm?download=true",
                repoUrl = "https://huggingface.co/usyless/embeddinggemma-2-mt6993-npu/blob/main/embeddinggemma-2-text-vision-440m_MT6993_FP16SAFE.litertlm",
            ),
            ModelDownloadOption(
                title = "EmbeddingGemma 2 Text + Vision 440M (GPU / CPU)",
                subtitle = "Text + vision (~388 MB)",
                url = "https://huggingface.co/litert-community/embeddinggemma-2-text-vision-440m-litert-lm/resolve/main/embeddinggemma-2-text-vision-440m.litertlm?download=true",
                repoUrl = "https://huggingface.co/litert-community/embeddinggemma-2-text-vision-440m-litert-lm",
            ),
            ModelDownloadOption(
                title = "EmbeddingGemma 2 Multimodal 740M (GPU / CPU)",
                subtitle = "Text + vision + audio (~485 MB)",
                url = "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/embeddinggemma-2-740m.litertlm?download=true",
                repoUrl = "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm",
            ),
        )

        val PARAKEET_DOWNLOAD_LINKS: List<ModelDownloadOption> = listOf(
            ModelDownloadOption(
                title = "Parakeet TDT 0.6B v3 · MT6993 NPU (Recommended)",
                subtitle = "Dimensity 9500 NPU · 25 languages (~1.26 GB)",
                url = "https://huggingface.co/timmyboy26/parakeet-tdt-0.6b-v3-LiteRT-NPU/resolve/main/parakeet_tdt_0.6b_v3_5s_f32_stateful_MediaTek_MT6993.tflite?download=true",
                repoUrl = "https://huggingface.co/timmyboy26/parakeet-tdt-0.6b-v3-LiteRT-NPU",
            ),
            ModelDownloadOption(
                title = "Parakeet TDT 0.6B v3 (CPU / GPU)",
                subtitle = "INT8 stateful · 25 languages (~650 MB)",
                url = "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful.tflite?download=true",
                repoUrl = "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3",
            ),
        )

        /**
         * Moves [stagedFile] into its permanent slot path inside [modelsDir] without deleting the
         * previous model until the replacement succeeds. If a model with the exact same target name
         * already exists, it is temporarily backed up and restored on rename failure.
         */
        internal fun swapStagedModelIntoSlot(
            modelsDir: File,
            stagedFile: File,
            slot: ModelSlot,
            finalDisplayName: String,
            renameFile: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) },
        ): File {
            val targetFile = File(modelsDir, "${slot.prefix}__$finalDisplayName")
            val backupFile = if (targetFile.exists()) {
                File(modelsDir, "${slot.prefix}__previous.bak").also { bak ->
                    if (bak.exists()) bak.delete()
                    if (!renameFile(targetFile, bak)) {
                        stagedFile.delete()
                        error("Failed to back up existing model file before replacement.")
                    }
                }
            } else {
                null
            }

            if (!renameFile(stagedFile, targetFile)) {
                val restored = if (backupFile != null && backupFile.exists() && !targetFile.exists()) {
                    renameFile(backupFile, targetFile)
                } else {
                    true
                }
                stagedFile.delete()
                error(
                    if (restored) {
                        "Failed to finalize model file."
                    } else {
                        "Failed to finalize model file and restore previous backup."
                    },
                )
            }

            backupFile?.delete()
            modelsDir.listFiles()?.forEach { existing ->
                if (existing.isFile &&
                    existing != targetFile &&
                    existing.name.startsWith("${slot.prefix}__")
                ) {
                    existing.delete()
                }
            }
            return targetFile
        }

        /**
         * Returns true when an EmbeddingGemma 2 bundle is compiled for the Find X9 Pro's
         * MediaTek Dimensity 9500 (MT6993) NPU so NPU is chosen as its default accelerator backend.
         */
        fun prefersNpuBackend(
            displayName: String?,
            textBackends: List<BackendType> = emptyList(),
        ): Boolean {
            if (BackendType.NPU in textBackends) return true
            val lower = displayName.orEmpty().lowercase()
            return lower.contains("mt6993") ||
                lower.contains("_npu") ||
                lower.contains("-npu")
        }
    }
}
