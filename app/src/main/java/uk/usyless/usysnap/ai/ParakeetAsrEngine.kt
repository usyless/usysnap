package uk.usyless.usysnap.ai

import android.content.Context
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.google.ai.edge.litert.TensorType
import kotlinx.coroutines.CancellationException
import uk.usyless.usysnap.data.AcceleratorBackend
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private val TensorType.numElements: Int
    get() = layout!!.dimensions.fold(1, Int::times)

/**
 * On-device LiteRT runner for NVIDIA `parakeet-tdt-0.6b-v3` (`_5s_f32_stateful_*.tflite`).
 *
 * Follows Google's `litert-samples/samples/litert/speech_recognition` `LiteRtRunner` + `TdtDecoder`
 * architecture, with dedicated per-signature `TensorBuffer`s so NPU dispatch buffer registrations
 * stay valid across `encode` -> `decode` -> stateful `decode_1` transitions.
 *
 * Runs strictly inside the isolated `:ai` process under [LiteRtModelManager]'s `inferenceMutex`.
 */
class ParakeetAsrEngine(
    context: Context,
    modelPath: String,
    val backend: AcceleratorBackend,
) : AutoCloseable {

    private val tokenizer: ParakeetTokenizer = ParakeetTokenizer.fromAssets(context)
    private val cancelled = AtomicBoolean(false)

    private val env: Environment
    private val compiledModel: CompiledModel

    // Dedicated buffers per signature (encode / decode / decode_1)
    private val encodeInputs: List<TensorBuffer>
    private val encodeOutputs: List<TensorBuffer>
    private val expectedEncodeFloats: Int

    private val decodeInputs: List<TensorBuffer>
    private val decodeOutputs: List<TensorBuffer>
    private val maxTimeIndex: Int
    private val decodeNumTokenIds: Int
    private val numLogitsPerToken: Int
    private val numStates: Int

    private val decode1Inputs: List<TensorBuffer>?
    private val decode1Outputs: List<TensorBuffer>?
    private val hasDecode1: Boolean

    init {
        val file = File(modelPath)
        require(file.exists() && file.isFile) { "Parakeet TDT model file not found at $modelPath" }

        val targetAccel = when (backend) {
            AcceleratorBackend.NPU -> Accelerator.NPU
            AcceleratorBackend.GPU -> Accelerator.GPU
            AcceleratorBackend.CPU -> Accelerator.CPU
        }

        val createdEnv = if (targetAccel == Accelerator.NPU) {
            Environment.create(BuiltinNpuAcceleratorProvider(context))
        } else {
            Environment.create()
        }

        val createdModel = try {
            // Always include CPU as fallback for non-delegated subgraphs (e.g., LSTM decode ops)
            val accelerators = setOf(Accelerator.CPU, targetAccel)
            val options = CompiledModel.Options(accelerators)
            if (targetAccel == Accelerator.GPU) {
                options.gpuOptions = CompiledModel.GpuOptions(
                    precision = CompiledModel.GpuOptions.Precision.FP32,
                    constantTensorSharing = true,
                )
            }
            val initStart = System.currentTimeMillis()
            val model = CompiledModel.create(file.absolutePath, options, createdEnv)
            Log.i(TAG, "Initialized Parakeet TDT (${backend.label}) in ${System.currentTimeMillis() - initStart} ms")
            model
        } catch (t: Throwable) {
            try { createdEnv.close() } catch (_: Throwable) {}
            throw t
        }

        env = createdEnv
        compiledModel = createdModel

        try {
            encodeInputs = compiledModel.createInputBuffers(ENCODE_SIGNATURE)
            encodeOutputs = compiledModel.createOutputBuffers(ENCODE_SIGNATURE)
            expectedEncodeFloats = compiledModel.getInputTensorType(inputName(0), ENCODE_SIGNATURE).numElements

            decodeInputs = compiledModel.createInputBuffers(DECODE_SIGNATURE)
            decodeOutputs = compiledModel.createOutputBuffers(DECODE_SIGNATURE)
            maxTimeIndex = compiledModel.getInputTensorType(inputName(0), DECODE_SIGNATURE).numElements /
                ENCODER_HIDDEN_DIM
            decodeNumTokenIds = compiledModel.getInputTensorType(inputName(1), DECODE_SIGNATURE).numElements
            numLogitsPerToken = compiledModel.getOutputTensorType(outputName(0), DECODE_SIGNATURE).numElements /
                decodeNumTokenIds /
                maxTimeIndex
            numStates = compiledModel.getInputTensorType(inputName(2), DECODE_SIGNATURE).numElements

            val d1In = runCatching { compiledModel.createInputBuffers(DECODE_1_SIGNATURE) }.getOrNull()
            val d1Out = if (d1In != null) {
                runCatching { compiledModel.createOutputBuffers(DECODE_1_SIGNATURE) }.getOrNull()
            } else {
                null
            }
            if (d1In != null && d1Out != null) {
                decode1Inputs = d1In
                decode1Outputs = d1Out
                hasDecode1 = true
            } else {
                d1In?.forEach { try { it.close() } catch (_: Throwable) {} }
                d1Out?.forEach { try { it.close() } catch (_: Throwable) {} }
                decode1Inputs = null
                decode1Outputs = null
                hasDecode1 = false
            }

            Log.i(
                TAG,
                "Parakeet TDT tensors: encodeIn=$expectedEncodeFloats maxTime=$maxTimeIndex " +
                    "decodeTokens=$decodeNumTokenIds logitsPerTok=$numLogitsPerToken " +
                    "states=$numStates statefulDecode1=$hasDecode1",
            )
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    fun cancel() {
        cancelled.set(true)
    }

    /**
     * Transcribes an entire 16 kHz mono float32 waveform using overlapping 5-second windows
     * (2-second overlap / 3-second step) merged via TDT timestamps + [ParakeetTokenMerger].
     */
    fun transcribeMono16k(
        samples: FloatArray,
        onWindowProgress: (windowIndex: Int, totalWindows: Int) -> Unit = { _, _ -> },
    ): String {
        cancelled.set(false)
        if (samples.isEmpty()) return ""

        val windowSize = ParakeetMelSpectrogram.WINDOW_SAMPLES // 80,000 (5.0 s)
        val overlapSize = OVERLAP_SAMPLES                      // 32,000 (2.0 s)
        val stepSize = windowSize - overlapSize                // 48,000 (3.0 s)

        // Single-window fast path for recordings <= 5.0 seconds (zero stitching overhead)
        if (samples.size <= windowSize) {
            checkNotCancelled()
            onWindowProgress(0, 1)
            val mel = ParakeetMelSpectrogram.compute(samples, samples.size)
            val tokens = recognizeWindow(mel)
            val ids = IntArray(tokens.size) { i -> tokens[i].first }
            return tokenizer.decode(ids)
        }

        // Compute window starts matching Google's FileAudioSource:
        // start = 0, step, 2*step, ... while there are new samples past the previous window's end
        val windowStarts = ArrayList<Int>()
        windowStarts.add(0)
        var nextStart = stepSize
        while (nextStart + overlapSize < samples.size) {
            windowStarts.add(nextStart)
            nextStart += stepSize
        }

        val merger = ParakeetTokenMerger(
            decodeTokens = { ids -> tokenizer.decode(ids) },
            overlapRatio = overlapSize.toFloat() / windowSize.toFloat(),
        )

        val windowBuf = FloatArray(windowSize)
        val totalWindows = windowStarts.size
        for ((idx, start) in windowStarts.withIndex()) {
            checkNotCancelled()
            onWindowProgress(idx, totalWindows)
            val validLen = minOf(windowSize, samples.size - start)
            System.arraycopy(samples, start, windowBuf, 0, validLen)
            val mel = ParakeetMelSpectrogram.compute(windowBuf, validLen)
            val tokens = recognizeWindow(mel)
            merger.acceptWindow(tokens, maxTimeIndex)
        }

        return merger.finish()
    }

    private fun recognizeWindow(features: FloatArray): List<Pair<Int, Int>> {
        checkNotCancelled()
        val encodeFeatureBuf = padOrTruncateFeatures(features, expectedEncodeFloats)
        encodeInputs[0].writeFloat(encodeFeatureBuf)
        compiledModel.run(encodeInputs, encodeOutputs, ENCODE_SIGNATURE)

        checkNotCancelled()
        val encoderOutput = encodeOutputs[0].readFloat()
        return decodeTdt(encoderOutput)
    }

    private fun decodeTdt(encoderOutput: FloatArray): List<Pair<Int, Int>> {
        val emitted = ArrayList<Pair<Int, Int>>()

        // Copy encoder output into decode's dedicated input buffer (and decode_1 lazily if needed)
        decodeInputs[0].writeFloat(encoderOutput)
        val zeroStates = FloatArray(numStates)
        decodeInputs[2].writeFloat(zeroStates)
        decodeInputs[3].writeFloat(zeroStates)

        var usingDecode1 = false
        var decode1EncoderLoaded = false

        val decodeTokenIds = IntArray(decodeNumTokenIds)
        decodeTokenIds[0] = ParakeetTokenizer.BLANK_TOKEN_ID
        val decode1TokenIds = IntArray(1)

        var tokenIndex = 0
        var timeIndex = 0
        var symbolsAtCurrentFrame = 0

        while (timeIndex < maxTimeIndex) {
            checkNotCancelled()

            val logits: FloatArray
            val numInferenceTokenIds: Int
            if (!usingDecode1) {
                decodeInputs[1].writeInt(decodeTokenIds)
                compiledModel.run(decodeInputs, decodeOutputs, DECODE_SIGNATURE)
                logits = decodeOutputs[0].readFloat()
                numInferenceTokenIds = decodeNumTokenIds
            } else {
                val d1In = decode1Inputs!!
                val d1Out = decode1Outputs!!
                d1In[1].writeInt(decode1TokenIds)
                compiledModel.run(d1In, d1Out, DECODE_1_SIGNATURE)
                logits = d1Out[0].readFloat()
                numInferenceTokenIds = 1
            }

            val baseOffset = (timeIndex * numInferenceTokenIds + tokenIndex) * numLogitsPerToken
            val endOfDurations = baseOffset + numLogitsPerToken
            val endOfVocab = endOfDurations - NUM_DURATIONS

            // Argmax over token vocabulary + blank
            var bestToken = 0
            var bestTokenVal = Float.NEGATIVE_INFINITY
            for (i in baseOffset until endOfVocab) {
                val v = logits[i]
                if (v > bestTokenVal) {
                    bestTokenVal = v
                    bestToken = i - baseOffset
                }
            }

            // Argmax over TDT duration heads (0, 1, 2, 3, 4 frames)
            var bestDuration = 0
            var bestDurVal = Float.NEGATIVE_INFINITY
            for (i in endOfVocab until endOfDurations) {
                val v = logits[i]
                if (v > bestDurVal) {
                    bestDurVal = v
                    bestDuration = i - endOfVocab
                }
            }

            val isBlank = bestToken == ParakeetTokenizer.BLANK_TOKEN_ID
            if (!isBlank) {
                emitted.add(bestToken to timeIndex)

                if (!usingDecode1) {
                    tokenIndex += 1
                    if (tokenIndex < decodeNumTokenIds) {
                        decodeTokenIds[tokenIndex] = bestToken
                    } else if (hasDecode1) {
                        // Transition from stateless `decode` prefix to stateful `decode_1`:
                        // `decodeOutputs[1..2]` hold the LSTM states after consuming the K filled tokens.
                        val d1In = decode1Inputs!!
                        if (!decode1EncoderLoaded) {
                            d1In[0].writeFloat(encoderOutput)
                            decode1EncoderLoaded = true
                        }
                        d1In[2].writeFloat(decodeOutputs[1].readFloat())
                        d1In[3].writeFloat(decodeOutputs[2].readFloat())
                        decode1TokenIds[0] = bestToken
                        tokenIndex = 0
                        usingDecode1 = true
                    } else {
                        break
                    }
                } else {
                    // Stateful RNN-T step: advance LSTM states ONLY on non-blank emissions
                    val d1In = decode1Inputs!!
                    val d1Out = decode1Outputs!!
                    d1In[2].writeFloat(d1Out[1].readFloat())
                    d1In[3].writeFloat(d1Out[2].readFloat())
                    decode1TokenIds[0] = bestToken
                }
            }

            if (bestDuration == 0) {
                if (isBlank) {
                    timeIndex += 1
                    symbolsAtCurrentFrame = 0
                } else {
                    symbolsAtCurrentFrame += 1
                    if (symbolsAtCurrentFrame >= MAX_SYMBOLS_PER_STEP) {
                        timeIndex += 1
                        symbolsAtCurrentFrame = 0
                    }
                }
            } else {
                timeIndex += bestDuration
                symbolsAtCurrentFrame = 0
            }
        }

        return emitted
    }

    private fun checkNotCancelled() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw CancellationException("Parakeet transcription cancelled")
        }
    }

    override fun close() {
        closeBuffersSafely(encodeInputs)
        closeBuffersSafely(encodeOutputs)
        closeBuffersSafely(decodeInputs)
        closeBuffersSafely(decodeOutputs)
        closeBuffersSafely(decode1Inputs)
        closeBuffersSafely(decode1Outputs)
        try { compiledModel.close() } catch (_: Throwable) {}
        try { env.close() } catch (_: Throwable) {}
    }

    private fun closeBuffersSafely(buffers: List<TensorBuffer>?) {
        buffers?.forEach { buf ->
            try { buf.close() } catch (_: Throwable) {}
        }
    }

    companion object {
        private const val TAG = "ParakeetAsrEngine"
        const val ENCODE_SIGNATURE = "encode"
        const val DECODE_SIGNATURE = "decode"
        const val DECODE_1_SIGNATURE = "decode_1"

        private const val ENCODER_HIDDEN_DIM = 1024
        private const val NUM_DURATIONS = 5
        private const val MAX_SYMBOLS_PER_STEP = 10
        private const val OVERLAP_SAMPLES = 2 * ParakeetMelSpectrogram.SAMPLE_RATE_HZ // 2.0 s

        private fun inputName(index: Int) = "args_$index"
        private fun outputName(index: Int) = "output_$index"

        internal fun padOrTruncateFeatures(features: FloatArray, expectedCount: Int): FloatArray = when {
            features.size == expectedCount -> features
            features.size < expectedCount -> features.copyOf(expectedCount)
            else -> features.copyOfRange(features.size - expectedCount, features.size)
        }

        /**
         * Validates that [modelPath] is a real Parakeet TDT 0.6B v3 LiteRT `.tflite` model
         * exposing the required `encode` (`[1, 128, 500]`) and `decode` signatures.
         * Runs inside `:ai` and releases all resources immediately.
         */
        fun inspectTfliteModel(context: Context, modelPath: String): Pair<Boolean, String?> {
            val file = File(modelPath)
            if (!file.exists() || !file.isFile) {
                return false to "Model file not found."
            }
            if (file.length() < 16L) {
                return false to "File is too small to be a valid .tflite model."
            }
            // Quick FlatBuffer TFLite magic check ("TFL3" at offset 4..7)
            val header = ByteArray(8)
            try {
                file.inputStream().use { input ->
                    val read = input.read(header)
                    if (read < 8) {
                        return false to "File header is incomplete."
                    }
                }
            } catch (t: Throwable) {
                return false to (t.message ?: t.javaClass.simpleName)
            }
            val magic = String(header, 4, 4, Charsets.US_ASCII)
            if (magic != "TFL3") {
                return false to "Selected file is not a valid LiteRT .tflite model (missing TFL3 header)."
            }

            // Try opening with NPU+CPU first (for MT6993 AOT NPU models), falling back to CPU-only
            val prefersNpu = ModelStorageManager.prefersNpuBackend(file.name)
            val env = if (prefersNpu) {
                runCatching { Environment.create(BuiltinNpuAcceleratorProvider(context)) }
                    .getOrElse { Environment.create() }
            } else {
                Environment.create()
            }
            return try {
                val accelSet = if (prefersNpu) {
                    setOf(Accelerator.NPU, Accelerator.CPU)
                } else {
                    setOf(Accelerator.CPU)
                }
                val model = CompiledModel.create(file.absolutePath, CompiledModel.Options(accelSet), env)
                model.use { cm ->
                    val encElems = cm.getInputTensorType(inputName(0), ENCODE_SIGNATURE).numElements
                    if (encElems != ParakeetMelSpectrogram.N_MELS * ParakeetMelSpectrogram.N_FRAMES) {
                        return false to "Unexpected Parakeet encoder input size ($encElems; expected 64000 for 5s 128-mel)."
                    }
                    // Verify decode signature exists
                    val decTokens = cm.getInputTensorType(inputName(1), DECODE_SIGNATURE).numElements
                    val maxTime = cm.getInputTensorType(inputName(0), DECODE_SIGNATURE).numElements /
                        ENCODER_HIDDEN_DIM
                    val logitsPerTok = cm.getOutputTensorType(outputName(0), DECODE_SIGNATURE).numElements /
                        decTokens / maxTime
                    if (logitsPerTok != ParakeetTokenizer.BLANK_TOKEN_ID + 1 + NUM_DURATIONS) {
                        return false to "Unexpected Parakeet TDT vocab/logits size ($logitsPerTok; expected 8198)."
                    }
                    val hasStateful = runCatching {
                        cm.getInputTensorType(inputName(1), DECODE_1_SIGNATURE)
                        true
                    }.getOrDefault(false)
                    true to if (hasStateful) "5s Stateful TDT · 25 Languages" else "5s TDT · 25 Languages"
                }
            } catch (t: Throwable) {
                false to (t.message ?: t.javaClass.simpleName)
            } finally {
                try { env.close() } catch (_: Throwable) {}
            }
        }
    }
}
