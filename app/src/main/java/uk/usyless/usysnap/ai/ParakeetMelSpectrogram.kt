package uk.usyless.usysnap.ai

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin 128-bin Slaney log-mel spectrogram extractor matching NVIDIA NeMo
 * `ParakeetFeatureExtractor` and Google's LiteRT `speech_recognition` sample:
 *
 * - Sample rate: 16,000 Hz
 * - Pre-emphasis: 0.97 (`y[i] = x[i] - 0.97 * x[i - 1]`)
 * - FFT size: 512 (257 frequency bins), Hann window 400 samples (25 ms) centered in FFT frame
 * - Hop length: 160 samples (10 ms)
 * - Center padding: `nFFT / 2 = 256` samples with reflect padding (matching librosa / PyTorch STFT)
 * - Mel filterbank: 128 triangular bins, Slaney mel scale + Slaney area normalization (`0..8000 Hz`)
 * - Log transform: `ln(melPower + 2^-24)`
 * - Normalization: per-mel-bin mean and sample std (`N - 1`, `eps = 1e-5`) across valid frames only
 * - Output layout: `[128, 500]` row-major (`result[mel * 500 + frame]`), zero-padded past valid frames
 */
object ParakeetMelSpectrogram {

    const val SAMPLE_RATE_HZ = 16_000
    const val N_FFT = 512
    const val WIN_LENGTH = 400
    const val HOP_LENGTH = 160
    const val N_MELS = 128
    const val N_FRAMES = 500
    const val WINDOW_SAMPLES = N_FRAMES * HOP_LENGTH // 80,000 samples = 5.0 s
    const val PREEMPHASIS = 0.97f

    private const val NUM_FREQ_BINS = N_FFT / 2 + 1 // 257
    private const val PAD = N_FFT / 2               // 256
    private const val WIN_OFFSET = (N_FFT - WIN_LENGTH) / 2 // 56
    private const val NORM_EPS = 1e-5f
    private val LOG_ZERO_GUARD = 2.0f.pow(-24) // ~5.96e-8

    // Periodic 400-sample Hann window (matches librosa / NeMo / PyTorch hann_window(400, periodic=True))
    private val HANN_WINDOW: FloatArray = FloatArray(WIN_LENGTH) { n ->
        (0.5 * (1.0 - cos(2.0 * PI * n / WIN_LENGTH))).toFloat()
    }

    // Sparse representation of the 128 x 257 Slaney mel filterbank for fast O(N_FFT) matrix multiply
    private class MelBand(
        val startBin: Int,
        val weights: FloatArray,
    )

    private val MEL_FILTERBANK: Array<MelBand> by lazy { buildSlaneyMelFilterbank() }

    /**
     * Extracts normalized `[128, 500]` log-mel features for a `<= 5.0 s` 16 kHz mono float32 window.
     *
     * @param audio 16 kHz mono waveform in `[-1, 1]`.
     * @param validSampleCount number of real (non-zero-padded) samples at the start of [audio].
     */
    fun compute(
        audio: FloatArray,
        validSampleCount: Int = audio.size,
    ): FloatArray {
        val validSamples = validSampleCount.coerceIn(0, min(audio.size, WINDOW_SAMPLES))
        if (validSamples == 0) {
            return FloatArray(N_MELS * N_FRAMES)
        }

        // 1. Pre-emphasis on valid samples
        val emphasized = FloatArray(validSamples)
        emphasized[0] = audio[0]
        for (i in 1 until validSamples) {
            emphasized[i] = audio[i] - PREEMPHASIS * audio[i - 1]
        }

        // 2. Center-pad signal by PAD (256) on both ends using reflect padding (matching librosa)
        val paddedLen = validSamples + 2 * PAD
        val padded = FloatArray(paddedLen)
        System.arraycopy(emphasized, 0, padded, PAD, validSamples)
        if (validSamples > 1) {
            for (i in 0 until PAD) {
                padded[PAD - 1 - i] = emphasized[reflectIndex(i + 1, validSamples)]
                padded[PAD + validSamples + i] = emphasized[reflectIndex(validSamples - 2 - i, validSamples)]
            }
        } else {
            val single = emphasized[0]
            for (i in 0 until PAD) {
                padded[i] = single
                padded[PAD + 1 + i] = single
            }
        }

        // Number of valid frames matches Google's MelSpectroProcessor: rawSpeech.size / hopLength
        val totalStftFrames = ((paddedLen - N_FFT) / HOP_LENGTH) + 1
        val validFrames = (validSamples / HOP_LENGTH).coerceIn(1, min(N_FRAMES, totalStftFrames))

        // 3. STFT power spectrum + Slaney mel projection + natural log
        val melLog = Array(N_MELS) { FloatArray(validFrames) }
        val re = FloatArray(N_FFT)
        val im = FloatArray(N_FFT)
        val powerSpec = FloatArray(NUM_FREQ_BINS)
        val filterbank = MEL_FILTERBANK

        for (f in 0 until validFrames) {
            val frameStart = f * HOP_LENGTH
            re.fill(0f)
            im.fill(0f)
            for (n in 0 until WIN_LENGTH) {
                re[WIN_OFFSET + n] = padded[frameStart + WIN_OFFSET + n] * HANN_WINDOW[n]
            }
            fftInPlace(re, im)
            for (k in 0 until NUM_FREQ_BINS) {
                powerSpec[k] = re[k] * re[k] + im[k] * im[k]
            }
            for (m in 0 until N_MELS) {
                val band = filterbank[m]
                var energy = 0f
                val weights = band.weights
                val start = band.startBin
                for (j in weights.indices) {
                    energy += powerSpec[start + j] * weights[j]
                }
                melLog[m][f] = ln(energy + LOG_ZERO_GUARD)
            }
        }

        // 4. Per-mel-band mean & sample std normalization across validFrames, padded to N_FRAMES
        val out = FloatArray(N_MELS * N_FRAMES)
        val denom = max(1, validFrames - 1).toDouble()
        for (m in 0 until N_MELS) {
            val row = melLog[m]
            var sum = 0.0
            for (f in 0 until validFrames) {
                sum += row[f].toDouble()
            }
            val mean = (sum / validFrames.toDouble()).toFloat()

            var sumSq = 0.0
            for (f in 0 until validFrames) {
                val d = (row[f] - mean).toDouble()
                sumSq += d * d
            }
            val invStd = 1.0f / (sqrt(sumSq / denom).toFloat() + NORM_EPS)

            val outRowOffset = m * N_FRAMES
            for (f in 0 until validFrames) {
                out[outRowOffset + f] = (row[f] - mean) * invStd
            }
        }

        return out
    }

    private fun reflectIndex(raw: Int, length: Int): Int {
        if (length <= 1) return 0
        var idx = raw
        val maxIdx = length - 1
        while (idx < 0 || idx > maxIdx) {
            if (idx < 0) idx = -idx
            if (idx > maxIdx) idx = 2 * maxIdx - idx
        }
        return idx
    }

    /**
     * Slaney mel scale (matching `librosa.filters.mel(..., htk=False, norm='slaney')`).
     */
    private fun hzToMelSlaney(hz: Double): Double {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0
        return if (hz >= minLogHz) {
            minLogMel + ln(hz / minLogHz) / logStep
        } else {
            hz / fSp
        }
    }

    private fun melToHzSlaney(mel: Double): Double {
        val fSp = 200.0 / 3.0
        val minLogHz = 1000.0
        val minLogMel = minLogHz / fSp
        val logStep = ln(6.4) / 27.0
        return if (mel >= minLogMel) {
            minLogHz * kotlin.math.exp(logStep * (mel - minLogMel))
        } else {
            fSp * mel
        }
    }

    private fun buildSlaneyMelFilterbank(): Array<MelBand> {
        val fMin = 0.0
        val fMax = SAMPLE_RATE_HZ / 2.0
        val melMin = hzToMelSlaney(fMin)
        val melMax = hzToMelSlaney(fMax)

        val melPoints = DoubleArray(N_MELS + 2) { i ->
            melMin + (melMax - melMin) * i / (N_MELS + 1)
        }
        val hzPoints = DoubleArray(N_MELS + 2) { i -> melToHzSlaney(melPoints[i]) }
        val fftFreqs = DoubleArray(NUM_FREQ_BINS) { k -> k.toDouble() * SAMPLE_RATE_HZ / N_FFT }

        return Array(N_MELS) { m ->
            val lower = hzPoints[m]
            val center = hzPoints[m + 1]
            val upper = hzPoints[m + 2]
            val enorm = 2.0 / (upper - lower)

            var firstNonZero = -1
            var lastNonZero = -1
            val dense = FloatArray(NUM_FREQ_BINS)
            for (k in 0 until NUM_FREQ_BINS) {
                val freq = fftFreqs[k]
                val lowSlope = (freq - lower) / (center - lower)
                val highSlope = (upper - freq) / (upper - center)
                val w = max(0.0, min(lowSlope, highSlope)) * enorm
                if (w > 0.0) {
                    dense[k] = w.toFloat()
                    if (firstNonZero < 0) firstNonZero = k
                    lastNonZero = k
                }
            }
            if (firstNonZero < 0) {
                MelBand(0, FloatArray(0))
            } else {
                MelBand(firstNonZero, dense.copyOfRange(firstNonZero, lastNonZero + 1))
            }
        }
    }

    /**
     * In-place radix-2 Cooley-Tukey FFT for [N_FFT] (512).
     */
    internal fun fftInPlace(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = -2.0 * PI / len
            val wLenRe = cos(ang).toFloat()
            val wLenIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    internal fun log10Compat(x: Float): Float = log10(x.toDouble()).toFloat()
}
