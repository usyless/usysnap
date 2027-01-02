package uk.usyless.usysnap.ai

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure-Kotlin, zero-allocation-per-sample speech clarity preprocessor designed specifically for
 * preparing voice recordings (including raw `UNPROCESSED` or muffled captures) for Gemma 4 E4B's
 * 16 kHz 128-bin log-mel Conformer audio encoder.
 *
 * Processing stages (all executed in 32-bit float at 16 kHz mono before final 16-bit WAV encoding):
 * 1. DC offset removal + 85 Hz 2nd-order Butterworth high-pass filter (removes rumble, wind, thuds).
 * 2. Gentle, artifact-free decision-directed Wiener spectral noise reduction (capped at -10 dB so
 *    it never introduces "musical noise", and bypassed when SNR is already clean or no pause exists).
 * 3. Adaptive de-muffle vocal clarity EQ: measures the spectral tilt between 187–625 Hz (low-mid
 *    mud) and 1.6–5.5 kHz (consonant intelligibility) on active speech frames; stays transparent
 *    (0 dB) on crisp recordings and smoothly boosts 3.1 kHz presence (up to +8 dB) while trimming
 *    260 Hz boom (up to -3.5 dB) on muffled recordings.
 * 4. Speech-gated soft-knee dynamic range leveler + target active-speech RMS normalization
 *    (-18 dBFS) + smooth `tanh` soft peak limiter (-0.2 dBFS ceiling, zero hard clipping).
 * 5. Conservative silence trimming (preserving 300 ms lead-in/lead-out padding so onset consonants
 *    are never clipped) and extreme internal pause compaction (> 2.8 s -> 0.70 s) to prevent
 *    silence-induced ASR hallucinations.
 */
object AudioSpeechEnhancer {

    const val SAMPLE_RATE_HZ = 16_000

    // High-pass cutoff (preserves deep male fundamental ~85 Hz while stripping sub-bass rumble/hum)
    private const val HPF_CUTOFF_HZ = 85.0

    // 256-point STFT (16 ms window, 8 ms hop -> 62.5 Hz bin spacing at 16 kHz)
    private const val FFT_SIZE = 256
    private const val HOP_SIZE = FFT_SIZE / 2
    private const val NUM_BINS = FFT_SIZE / 2 + 1 // 129 bins (0..8000 Hz)

    // Spectral bands for speech energy and muffle tilt measurement
    private const val SPEECH_BIN_START = 3   // 187.5 Hz
    private const val SPEECH_BIN_END = 96    // 6000 Hz
    private const val LOW_MID_BIN_START = 3  // 187.5 Hz
    private const val LOW_MID_BIN_END = 10   // 625 Hz
    private const val CLARITY_BIN_START = 26 // 1625 Hz
    private const val CLARITY_BIN_END = 88   // 5500 Hz

    // Adaptive de-muffle EQ reference & bounds
    private const val REFERENCE_CLEAR_TILT_DB = -10.5f
    private const val PRESENCE_EQ_HZ = 3_100.0
    private const val PRESENCE_EQ_Q = 0.72
    private const val MAX_PRESENCE_BOOST_DB = 8.0f
    private const val MUD_TRIM_EQ_HZ = 260.0
    private const val MUD_TRIM_EQ_Q = 0.90
    private const val MAX_MUD_TRIM_DB = 3.5f

    // Gentle Wiener noise floor bounds
    private const val WIENER_MIN_GAIN = 0.32f       // -9.9 dB max attenuation (prevents musical noise)
    private const val WIENER_DD_ALPHA = 0.92f       // Decision-directed smoothing
    private const val MIN_DENOISE_FRAMES = 40       // ~0.32 s minimum to estimate stationary noise

    // Dynamics & loudness calibration (-18 dBFS active speech RMS matches ASR training corpora)
    private const val TARGET_ACTIVE_RMS = 0.12589254f // 10^(-18 / 20)
    private const val MAX_PRE_GAIN = 40.0f            // +32 dB
    private const val MAX_TOTAL_GAIN = 50.0f          // +34 dB
    private const val COMP_THRESHOLD_DB = -16.0f
    private const val COMP_KNEE_DB = 6.0f
    private const val COMP_RATIO = 3.5f
    private const val COMP_ATTACK_SEC = 0.008
    private const val COMP_RELEASE_SEC = 0.120
    private const val LIMITER_KNEE = 0.85f
    private const val LIMITER_HEADROOM = 0.13f        // Asymptotic ceiling 0.98

    // Silence trimming / long pause compaction
    private const val FRAME_SAMPLES = 320             // 20 ms @ 16 kHz
    private const val EDGE_PAD_FRAMES = 15            // 300 ms lead-in / lead-out padding
    private const val LONG_GAP_TRIGGER_FRAMES = 140   // > 2.8 s continuous silence
    private const val COMPACTED_GAP_FRAMES = 35       // -> 0.70 s natural pause
    private const val CROSSFADE_SAMPLES = 240         // 15 ms cosine crossfade
    private const val EDGE_FADE_SAMPLES = 160         // 10 ms edge fade-in/out

    data class EnhancementMetrics(
        val inputPeak: Float,
        val outputRms: Float,
        val spectralTiltDb: Float,
        val presenceBoostDb: Float,
        val mudTrimDb: Float,
        val appliedDenoise: Boolean,
        val appliedGainDb: Float,
        val trimmedFromSamples: Int,
        val trimmedToSamples: Int,
    )

    data class EnhancementResult(
        val samples: FloatArray,
        val metrics: EnhancementMetrics,
    )

    /**
     * Enhances a 16 kHz mono float32 waveform (range `[-1, 1]`) for Gemma 4 ASR.
     * Input array is not mutated.
     */
    fun enhance(mono16k: FloatArray): EnhancementResult {
        if (mono16k.isEmpty()) {
            return EnhancementResult(
                samples = FloatArray(0),
                metrics = EnhancementMetrics(0f, 0f, 0f, 0f, 0f, false, 0f, 0, 0),
            )
        }

        // Sanitize non-finite values and measure raw peak
        val work = FloatArray(mono16k.size)
        var sum = 0.0
        var rawPeak = 0f
        for (i in mono16k.indices) {
            val v = mono16k[i]
            val clean = if (v.isFinite()) v else 0f
            work[i] = clean
            sum += clean
            val a = abs(clean)
            if (a > rawPeak) rawPeak = a
        }

        // Pure digital silence (all zeros / < -100 dBFS): avoid amplifying numerical noise
        if (rawPeak < 1e-5f) {
            return EnhancementResult(
                samples = FloatArray(0),
                metrics = EnhancementMetrics(rawPeak, 0f, 0f, 0f, 0f, false, 0f, mono16k.size, 0),
            )
        }

        // Stage 1: Remove DC mean & apply 85 Hz 2nd-order Butterworth HPF
        val mean = (sum / work.size).toFloat()
        for (i in work.indices) {
            work[i] -= mean
        }
        val hpf = BiquadFilter.highPass(HPF_CUTOFF_HZ, SAMPLE_RATE_HZ.toDouble(), q = 0.7071067811865476)
        hpf.processInPlace(work)

        // Stage 2: Analyze STFT for spectral tilt and apply gentle Wiener denoising if noise floor exists
        val stftOutcome = analyzeAndDenoiseStft(work)
        val processed = stftOutcome.samples

        // Stage 3: Adaptive de-muffle vocal clarity EQ (transparent on already-clear speech)
        val muffleDeficitDb = (REFERENCE_CLEAR_TILT_DB - stftOutcome.spectralTiltDb).coerceIn(0f, 14f)
        val presenceBoostDb = if (muffleDeficitDb > 1.5f) {
            ((muffleDeficitDb - 1.0f) * 0.65f).coerceIn(0f, MAX_PRESENCE_BOOST_DB)
        } else {
            0f
        }
        val mudTrimDb = if (muffleDeficitDb > 2.5f) {
            ((muffleDeficitDb - 2.5f) * 0.28f).coerceIn(0f, MAX_MUD_TRIM_DB)
        } else {
            0f
        }
        if (presenceBoostDb >= 0.4f) {
            val presenceEq = BiquadFilter.peakingEq(
                fcHz = PRESENCE_EQ_HZ,
                sampleRateHz = SAMPLE_RATE_HZ.toDouble(),
                q = PRESENCE_EQ_Q,
                gainDb = presenceBoostDb.toDouble(),
            )
            presenceEq.processInPlace(processed)
        }
        if (mudTrimDb >= 0.4f) {
            val mudEq = BiquadFilter.peakingEq(
                fcHz = MUD_TRIM_EQ_HZ,
                sampleRateHz = SAMPLE_RATE_HZ.toDouble(),
                q = MUD_TRIM_EQ_Q,
                gainDb = -mudTrimDb.toDouble(),
            )
            mudEq.processInPlace(processed)
        }

        // Stage 4: Speech-gated pre-leveling + soft-knee dynamic range compressor + -18 dBFS makeup + soft limiter
        val appliedGainLinear = levelCompressAndLimitInPlace(processed)
        val appliedGainDb = if (appliedGainLinear > 0f) (20.0 * log10(appliedGainLinear.toDouble())).toFloat() else 0f

        // Stage 5: Trim excessive leading/trailing silence and compact multi-second internal dead gaps
        val trimmed = trimSilenceAndCompactGaps(processed)
        val finalOut = if (trimmed.isNotEmpty()) trimmed else processed
        applyEdgeFadesInPlace(finalOut)

        val outRms = computeActiveSpeechRms(finalOut)
        return EnhancementResult(
            samples = finalOut,
            metrics = EnhancementMetrics(
                inputPeak = rawPeak,
                outputRms = outRms,
                spectralTiltDb = stftOutcome.spectralTiltDb,
                presenceBoostDb = presenceBoostDb,
                mudTrimDb = mudTrimDb,
                appliedDenoise = stftOutcome.appliedDenoise,
                appliedGainDb = appliedGainDb,
                trimmedFromSamples = mono16k.size,
                trimmedToSamples = finalOut.size,
            ),
        )
    }

    /**
     * Returns true if a normalized 16 kHz mono segment contains meaningful speech-level energy
     * (used to avoid sending pure-silence trailing chunks to Gemma 4).
     */
    fun hasSpeechActivity(samples: ShortArray): Boolean {
        if (samples.size < FRAME_SAMPLES) return false
        var activeFrames = 0
        val numFrames = samples.size / FRAME_SAMPLES
        for (f in 0 until numFrames) {
            val start = f * FRAME_SAMPLES
            var sumSq = 0.0
            for (i in start until start + FRAME_SAMPLES) {
                val v = samples[i].toDouble() / 32768.0
                sumSq += v * v
            }
            val rms = sqrt(sumSq / FRAME_SAMPLES)
            if (rms >= 0.014) {
                activeFrames++
                if (activeFrames >= 3) return true // >= 60 ms of speech-level energy
            }
        }
        return false
    }

    private data class StftOutcome(
        val samples: FloatArray,
        val spectralTiltDb: Float,
        val appliedDenoise: Boolean,
    )

    private fun analyzeAndDenoiseStft(signal: FloatArray): StftOutcome {
        val origLen = signal.size
        if (origLen < FFT_SIZE) {
            return StftOutcome(signal, REFERENCE_CLEAR_TILT_DB, appliedDenoise = false)
        }

        // Pad with HOP_SIZE zeros on both sides for exact sine-window 50% COLA reconstruction
        val paddedLen = origLen + 2 * HOP_SIZE
        val numFrames = ((paddedLen - FFT_SIZE) / HOP_SIZE) + 1
        if (numFrames <= 0) {
            return StftOutcome(signal, REFERENCE_CLEAR_TILT_DB, appliedDenoise = false)
        }

        val frameSpeechEnergy = FloatArray(numFrames)
        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)

        // Pass 1: Measure per-frame speech-band energy for noise floor & active speech detection
        for (frame in 0 until numFrames) {
            val offset = frame * HOP_SIZE - HOP_SIZE
            for (n in 0 until FFT_SIZE) {
                val idx = offset + n
                re[n] = if (idx in 0 until origLen) signal[idx] * SINE_WINDOW[n] else 0f
                im[n] = 0f
            }
            fftInPlace(re, im)
            var e = 0f
            for (k in SPEECH_BIN_START..SPEECH_BIN_END) {
                e += re[k] * re[k] + im[k] * im[k]
            }
            frameSpeechEnergy[frame] = e
        }

        val sortedEnergies = frameSpeechEnergy.copyOf().also { it.sort() }
        val p15Energy = sortedEnergies[(numFrames * 15 / 100).coerceIn(0, numFrames - 1)]
        val p85Energy = sortedEnergies[(numFrames * 85 / 100).coerceIn(0, numFrames - 1)]
        val maxEnergy = sortedEnergies[numFrames - 1]
        if (maxEnergy <= 1e-12f) {
            return StftOutcome(signal, REFERENCE_CLEAR_TILT_DB, appliedDenoise = false)
        }

        // Decide whether there is a genuine stationary noise floor distinct from speech
        val snrRatio = sqrt((p85Energy / (p15Energy + 1e-12f)).toDouble()).toFloat()
        val shouldDenoise = numFrames >= MIN_DENOISE_FRAMES &&
            p15Energy > 1e-10f &&
            snrRatio in 2.0f..60.0f

        val noisePsd = if (shouldDenoise) FloatArray(NUM_BINS) else null
        val noiseCutoff = sortedEnergies[(numFrames * 12 / 100).coerceIn(0, numFrames - 1)]
        // Cap at 0.5 * p85 so continuous nonstop speech (where p15 ~= p85) always selects active speech frames
        val activeCutoff = min(p85Energy * 0.50f, max(p15Energy * 3.0f, p85Energy * 0.10f))

        var noiseFrameCount = 0
        var activeLowMidSum = 0.0
        var activeClaritySum = 0.0
        var activeFrameCount = 0

        // Pass 2: Accumulate noise PSD (if denoising) and active-speech spectral tilt
        for (frame in 0 until numFrames) {
            val e = frameSpeechEnergy[frame]
            val isNoise = shouldDenoise && e <= noiseCutoff
            val isActive = e >= activeCutoff
            if (!isNoise && !isActive) continue

            val offset = frame * HOP_SIZE - HOP_SIZE
            for (n in 0 until FFT_SIZE) {
                val idx = offset + n
                re[n] = if (idx in 0 until origLen) signal[idx] * SINE_WINDOW[n] else 0f
                im[n] = 0f
            }
            fftInPlace(re, im)

            if (isNoise && noisePsd != null) {
                for (k in 0 until NUM_BINS) {
                    noisePsd[k] += re[k] * re[k] + im[k] * im[k]
                }
                noiseFrameCount++
            }
            if (isActive) {
                var lowE = 0.0
                for (k in LOW_MID_BIN_START..LOW_MID_BIN_END) {
                    lowE += (re[k] * re[k] + im[k] * im[k]).toDouble()
                }
                var highE = 0.0
                for (k in CLARITY_BIN_START..CLARITY_BIN_END) {
                    highE += (re[k] * re[k] + im[k] * im[k]).toDouble()
                }
                activeLowMidSum += lowE
                activeClaritySum += highE
                activeFrameCount++
            }
        }

        val spectralTiltDb = if (activeFrameCount > 0 && activeLowMidSum > 1e-12) {
            (10.0 * log10((activeClaritySum + 1e-12) / (activeLowMidSum + 1e-12))).toFloat()
        } else {
            REFERENCE_CLEAR_TILT_DB
        }

        if (!shouldDenoise || noisePsd == null || noiseFrameCount < 4) {
            return StftOutcome(signal, spectralTiltDb, appliedDenoise = false)
        }

        val invNoiseCount = 1f / noiseFrameCount.toFloat()
        for (k in 0 until NUM_BINS) {
            noisePsd[k] = (noisePsd[k] * invNoiseCount).coerceAtLeast(1e-12f)
        }

        // Pass 3: Decision-directed Wiener gain with frequency smoothing and -10 dB floor
        val outPadded = FloatArray(paddedLen)
        val prevPower = FloatArray(NUM_BINS)
        val prevGain = FloatArray(NUM_BINS) { 1f }
        val rawGain = FloatArray(NUM_BINS)
        val smoothGain = FloatArray(NUM_BINS)

        for (frame in 0 until numFrames) {
            val offset = frame * HOP_SIZE - HOP_SIZE
            for (n in 0 until FFT_SIZE) {
                val idx = offset + n
                re[n] = if (idx in 0 until origLen) signal[idx] * SINE_WINDOW[n] else 0f
                im[n] = 0f
            }
            fftInPlace(re, im)

            for (k in 0 until NUM_BINS) {
                val power = re[k] * re[k] + im[k] * im[k]
                val nPsd = noisePsd[k]
                val gamma = power / nPsd
                val xi = if (frame == 0) {
                    max(gamma - 1f, 0f)
                } else {
                    val prevCleanSnr = (prevGain[k] * prevGain[k] * prevPower[k]) / nPsd
                    WIENER_DD_ALPHA * prevCleanSnr + (1f - WIENER_DD_ALPHA) * max(gamma - 1f, 0f)
                }
                val g = (xi / (1f + xi)).coerceIn(WIENER_MIN_GAIN, 1f)
                rawGain[k] = g
                prevPower[k] = power
            }

            // 3-bin frequency smoothing eliminates isolated musical-noise peaks
            smoothGain[0] = rawGain[0]
            smoothGain[NUM_BINS - 1] = rawGain[NUM_BINS - 1]
            for (k in 1 until NUM_BINS - 1) {
                smoothGain[k] = 0.2f * rawGain[k - 1] + 0.6f * rawGain[k] + 0.2f * rawGain[k + 1]
            }
            for (k in 0 until NUM_BINS) {
                val g = smoothGain[k]
                prevGain[k] = g
                re[k] *= g
                im[k] *= g
                if (k in 1 until FFT_SIZE / 2) {
                    val mirror = FFT_SIZE - k
                    re[mirror] *= g
                    im[mirror] *= g
                }
            }

            ifftInPlace(re, im)

            val outOffset = frame * HOP_SIZE
            for (n in 0 until FFT_SIZE) {
                val dst = outOffset + n
                if (dst in 0 until paddedLen) {
                    outPadded[dst] += re[n] * SINE_WINDOW[n]
                }
            }
        }

        // Re-measure spectral tilt on the denoised signal? Actually measuring tilt on active
        // speech frames before denoising is already representative, and gently subtracting
        // stationary broadband noise only improves clarity further.
        val denoised = FloatArray(origLen)
        System.arraycopy(outPadded, HOP_SIZE, denoised, 0, origLen)
        return StftOutcome(denoised, spectralTiltDb, appliedDenoise = true)
    }

    private fun levelCompressAndLimitInPlace(samples: FloatArray): Float {
        val initialActiveRms = computeActiveSpeechRms(samples)
        if (initialActiveRms <= 1e-6f) return 1f

        val preGain = (TARGET_ACTIVE_RMS / initialActiveRms).coerceIn(0.25f, MAX_PRE_GAIN)
        for (i in samples.indices) {
            samples[i] *= preGain
        }

        // Smooth soft-knee dynamic range compressor (levels quiet muffled syllables & tames transients)
        val attackCoeff = exp(-1.0 / (COMP_ATTACK_SEC * SAMPLE_RATE_HZ)).toFloat()
        val releaseCoeff = exp(-1.0 / (COMP_RELEASE_SEC * SAMPLE_RATE_HZ)).toFloat()
        val halfKnee = COMP_KNEE_DB * 0.5f
        val slopeFactor = (1f / COMP_RATIO) - 1f
        var env = 0f

        for (i in samples.indices) {
            val x = samples[i]
            val level = abs(x)
            env = if (level > env) {
                attackCoeff * env + (1f - attackCoeff) * level
            } else {
                releaseCoeff * env + (1f - releaseCoeff) * level
            }
            if (env > 1e-6f) {
                val envDb = (20.0 * log10(env.toDouble())).toFloat()
                val gainDb = when {
                    envDb <= COMP_THRESHOLD_DB - halfKnee -> 0f
                    envDb >= COMP_THRESHOLD_DB + halfKnee -> (envDb - COMP_THRESHOLD_DB) * slopeFactor
                    else -> {
                        val delta = envDb - (COMP_THRESHOLD_DB - halfKnee)
                        slopeFactor * (delta * delta) / (2f * COMP_KNEE_DB)
                    }
                }
                if (gainDb < -0.05f) {
                    val compGain = 10.0.pow(gainDb / 20.0).toFloat()
                    samples[i] = x * compGain
                }
            }
        }

        // Post-compression active-speech RMS makeup to -18 dBFS + smooth tanh soft limiter
        val postCompRms = computeActiveSpeechRms(samples)
        val maxMakeup = (MAX_TOTAL_GAIN / preGain).coerceAtLeast(1f)
        val makeupGain = if (postCompRms > 1e-6f) {
            (TARGET_ACTIVE_RMS / postCompRms).coerceIn(0.5f, min(4.0f, maxMakeup))
        } else {
            1f
        }

        for (i in samples.indices) {
            val y = samples[i] * makeupGain
            val ay = abs(y)
            samples[i] = if (ay <= LIMITER_KNEE) {
                y
            } else {
                val sign = if (y >= 0f) 1f else -1f
                val excess = (ay - LIMITER_KNEE) / LIMITER_HEADROOM
                sign * (LIMITER_KNEE + LIMITER_HEADROOM * tanh(excess.toDouble()).toFloat())
            }
        }
        return preGain * makeupGain
    }

    internal fun computeActiveSpeechRms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        val numFrames = samples.size / FRAME_SAMPLES
        if (numFrames == 0) {
            var sumSq = 0.0
            for (v in samples) sumSq += (v * v).toDouble()
            return sqrt(sumSq / samples.size).toFloat()
        }
        val frameRms = FloatArray(numFrames)
        var maxRms = 0f
        for (f in 0 until numFrames) {
            val start = f * FRAME_SAMPLES
            var sumSq = 0.0
            for (i in start until start + FRAME_SAMPLES) {
                val v = samples[i].toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / FRAME_SAMPLES).toFloat()
            frameRms[f] = rms
            if (rms > maxRms) maxRms = rms
        }
        if (maxRms <= 1e-7f) return 0f

        val threshold = max(maxRms * 0.12f, 1e-5f)
        var sumSqActive = 0.0
        var activeCount = 0
        for (r in frameRms) {
            if (r >= threshold) {
                sumSqActive += (r * r).toDouble()
                activeCount++
            }
        }
        if (activeCount == 0) return maxRms
        return sqrt(sumSqActive / activeCount).toFloat()
    }

    private fun trimSilenceAndCompactGaps(samples: FloatArray): FloatArray {
        val numFrames = samples.size / FRAME_SAMPLES
        if (numFrames < 6) return samples

        val frameRms = FloatArray(numFrames)
        var maxRms = 0f
        for (f in 0 until numFrames) {
            val start = f * FRAME_SAMPLES
            var sumSq = 0.0
            for (i in start until start + FRAME_SAMPLES) {
                val v = samples[i].toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / FRAME_SAMPLES).toFloat()
            frameRms[f] = rms
            if (rms > maxRms) maxRms = rms
        }
        if (maxRms <= 1e-5f) return samples

        val sorted = frameRms.copyOf().also { it.sort() }
        val noiseFloor = sorted[(numFrames * 15 / 100).coerceIn(0, numFrames - 1)]
        val speechThreshold = min(
            max(0.014f, noiseFloor * 2.2f),
            maxRms * 0.35f,
        ).coerceAtLeast(1e-4f)

        val isSpeech = BooleanArray(numFrames) { f -> frameRms[f] >= speechThreshold }
        var firstSpeech = -1
        var lastSpeech = -1
        for (f in 0 until numFrames) {
            if (isSpeech[f]) {
                if (firstSpeech < 0) firstSpeech = f
                lastSpeech = f
            }
        }
        if (firstSpeech < 0) return samples

        val startFrame = (firstSpeech - EDGE_PAD_FRAMES).coerceAtLeast(0)
        val endFrameExclusive = (lastSpeech + 1 + EDGE_PAD_FRAMES).coerceAtMost(numFrames)

        // Identify segments to keep, compacting only very long internal silences (> 2.8 s -> 0.70 s)
        val keepRanges = ArrayList<IntRange>()
        var segStart = startFrame
        var f = startFrame
        while (f < endFrameExclusive) {
            if (!isSpeech[f]) {
                val gapStart = f
                while (f < endFrameExclusive && !isSpeech[f]) f++
                val gapLen = f - gapStart
                if (gapLen > LONG_GAP_TRIGGER_FRAMES) {
                    val leftKeepEnd = gapStart + COMPACTED_GAP_FRAMES / 2
                    val rightKeepStart = f - (COMPACTED_GAP_FRAMES - COMPACTED_GAP_FRAMES / 2)
                    if (leftKeepEnd > segStart) {
                        keepRanges.add(segStart until leftKeepEnd)
                    }
                    segStart = rightKeepStart
                }
            } else {
                f++
            }
        }
        if (endFrameExclusive > segStart) {
            keepRanges.add(segStart until endFrameExclusive)
        }
        if (keepRanges.isEmpty()) return samples

        // Fast path: single contiguous range (just edge trim)
        if (keepRanges.size == 1) {
            val r = keepRanges[0]
            val s0 = r.first * FRAME_SAMPLES
            val s1 = min((r.last + 1) * FRAME_SAMPLES, samples.size)
            return if (s0 == 0 && s1 == samples.size) samples else samples.copyOfRange(s0, s1)
        }

        // Stitch compacted ranges with smooth 15 ms cosine crossfades
        val totalSamples = keepRanges.sumOf { r ->
            val s0 = r.first * FRAME_SAMPLES
            val s1 = min((r.last + 1) * FRAME_SAMPLES, samples.size)
            (s1 - s0).coerceAtLeast(0)
        } - (keepRanges.size - 1) * CROSSFADE_SAMPLES
        if (totalSamples <= 0) return samples

        val out = FloatArray(totalSamples)
        var writePos = 0
        keepRanges.forEachIndexed { idx, r ->
            val s0 = r.first * FRAME_SAMPLES
            val s1 = min((r.last + 1) * FRAME_SAMPLES, samples.size)
            val len = s1 - s0
            if (idx == 0) {
                System.arraycopy(samples, s0, out, 0, len)
                writePos = len
            } else {
                val xfade = minOf(CROSSFADE_SAMPLES, writePos, len)
                val xfadeStart = writePos - xfade
                for (i in 0 until xfade) {
                    val t = i.toFloat() / xfade.toFloat()
                    val fadeIn = 0.5f * (1f - cos(PI * t).toFloat())
                    val fadeOut = 1f - fadeIn
                    out[xfadeStart + i] = out[xfadeStart + i] * fadeOut + samples[s0 + i] * fadeIn
                }
                val rem = len - xfade
                if (rem > 0) {
                    System.arraycopy(samples, s0 + xfade, out, writePos, rem)
                    writePos += rem
                }
            }
        }
        return if (writePos == out.size) out else out.copyOf(writePos)
    }

    private fun applyEdgeFadesInPlace(samples: FloatArray) {
        val fadeLen = min(EDGE_FADE_SAMPLES, samples.size / 4)
        if (fadeLen <= 1) return
        for (i in 0 until fadeLen) {
            val g = 0.5f * (1f - cos(PI * i / fadeLen).toFloat())
            samples[i] *= g
            samples[samples.size - 1 - i] *= g
        }
    }

    /**
     * In-place radix-2 Cooley-Tukey FFT for fixed size [FFT_SIZE] (256).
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

    internal fun ifftInPlace(re: FloatArray, im: FloatArray) {
        val n = re.size
        for (i in 0 until n) im[i] = -im[i]
        fftInPlace(re, im)
        val invN = 1f / n.toFloat()
        for (i in 0 until n) {
            re[i] *= invN
            im[i] = -im[i] * invN
        }
    }

    private val SINE_WINDOW: FloatArray = FloatArray(FFT_SIZE) { n ->
        sin(PI * (n + 0.5) / FFT_SIZE).toFloat()
    }
}

/**
 * Direct Form II Transposed biquad filter with Double-precision state for numerical stability
 * at low cutoff frequencies (e.g., 85 Hz HPF @ 16 kHz or 7.2 kHz anti-aliasing LPF @ 96 kHz).
 */
internal class BiquadFilter(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double,
) {
    private var z1: Double = 0.0
    private var z2: Double = 0.0

    fun processSample(x: Float): Float {
        val xd = x.toDouble()
        val y = b0 * xd + z1
        z1 = b1 * xd - a1 * y + z2
        z2 = b2 * xd - a2 * y
        return y.toFloat()
    }

    fun processInPlace(samples: FloatArray) {
        var lz1 = z1
        var lz2 = z2
        for (i in samples.indices) {
            val xd = samples[i].toDouble()
            val y = b0 * xd + lz1
            lz1 = b1 * xd - a1 * y + lz2
            lz2 = b2 * xd - a2 * y
            samples[i] = y.toFloat()
        }
        z1 = lz1
        z2 = lz2
    }

    companion object {
        fun lowPass(fcHz: Double, sampleRateHz: Double, q: Double): BiquadFilter {
            val clampedFc = fcHz.coerceIn(10.0, sampleRateHz * 0.49)
            val w0 = 2.0 * PI * clampedFc / sampleRateHz
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            val b0 = ((1.0 - cosW0) * 0.5) / a0
            val b1 = (1.0 - cosW0) / a0
            val b2 = b0
            val a1 = (-2.0 * cosW0) / a0
            val a2 = (1.0 - alpha) / a0
            return BiquadFilter(b0, b1, b2, a1, a2)
        }

        fun highPass(fcHz: Double, sampleRateHz: Double, q: Double): BiquadFilter {
            val clampedFc = fcHz.coerceIn(10.0, sampleRateHz * 0.49)
            val w0 = 2.0 * PI * clampedFc / sampleRateHz
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            val b0 = ((1.0 + cosW0) * 0.5) / a0
            val b1 = (-(1.0 + cosW0)) / a0
            val b2 = b0
            val a1 = (-2.0 * cosW0) / a0
            val a2 = (1.0 - alpha) / a0
            return BiquadFilter(b0, b1, b2, a1, a2)
        }

        fun peakingEq(fcHz: Double, sampleRateHz: Double, q: Double, gainDb: Double): BiquadFilter {
            val clampedFc = fcHz.coerceIn(10.0, sampleRateHz * 0.49)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * clampedFc / sampleRateHz
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha / a
            val b0 = (1.0 + alpha * a) / a0
            val b1 = (-2.0 * cosW0) / a0
            val b2 = (1.0 - alpha * a) / a0
            val a1 = (-2.0 * cosW0) / a0
            val a2 = (1.0 - alpha / a) / a0
            return BiquadFilter(b0, b1, b2, a1, a2)
        }
    }
}

/**
 * 6th-order Butterworth anti-aliasing low-pass filter (3 cascaded biquad sections) for
 * clean downsampling to 16 kHz without high-frequency aliasing folding back into speech bands.
 */
internal class AntiAliasingFilter(
    cutoffHz: Double,
    sampleRateHz: Double,
) {
    private val stage1 = BiquadFilter.lowPass(cutoffHz, sampleRateHz, q = 0.5176380902050415)
    private val stage2 = BiquadFilter.lowPass(cutoffHz, sampleRateHz, q = 0.7071067811865476)
    private val stage3 = BiquadFilter.lowPass(cutoffHz, sampleRateHz, q = 1.9318516525781366)

    fun processSample(x: Float): Float {
        val s1 = stage1.processSample(x)
        val s2 = stage2.processSample(s1)
        return stage3.processSample(s2)
    }
}
