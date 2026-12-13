package org.example.voicepitchlooper

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Experimental voiced-speech pitch synchronous overlap-and-add shifter.
 *
 * This is a deliberately dependency-free prototype, NOT the Rubber Band engine.
 * For periodic input it copies waveform fragments without resampling them,
 * aiming to preserve vocal formants better than the v0.2 2-head granulator.
 *
 * Source peak marks are estimated near successive pitch periods, not from a
 * robust glottal closure detector. Breath, consonants and rapidly changing
 * fundamentals can still sound rough; comparisons must be made on device.
 *
 * Latency: 8192 samples (~171ms) plus platform/PC buffers.
 * Supports any input block size, 48kHz mono PCM16.
 */
/**
 * Per-input-block correlation memo shared only by synchronized CEG voices.
 * No allocation or changing the algorithm in the audio callback.
 * Cache is discarded at every 20-ms frame to ensure input snapshots match.
 */
class SharedPeriodicityCache {
    private val mark = DoubleArray(96)
    private val period = DoubleArray(96)
    private val coherence = FloatArray(96)
    private var count = 0

    fun clear() { count = 0 }

    fun lookup(sourceMark: Double, sourcePeriod: Double): Double {
        for (i in 0 until count) {
            if (mark[i] == sourceMark && period[i] == sourcePeriod)
                return coherence[i].toDouble()
        }
        return Double.NaN
    }

    fun remember(sourceMark: Double, sourcePeriod: Double, result: Float) {
        if (count >= mark.size) return
        mark[count] = sourceMark
        period[count] = sourcePeriod
        coherence[count] = result
        count++
    }
}

class PitchShifter(private val maxRatio: Double = 3.5,
                   private val minRatio: Double = 0.5,
                   private val sharedCoherence: SharedPeriodicityCache? = null,
                   enableShortGapLegato: Boolean = false,
                   private val inverseMidiGrains: Boolean = false) {
    companion object {
        private val MUTE_STEP = 1.0 - kotlin.math.sqrt(1.0 - 0.008)
        private val PITCH_STEP = 1.0 - kotlin.math.sqrt(1.0 - 0.0034)
        private val VOICED_STEP = 1.0 - kotlin.math.sqrt(1.0 - 0.0024)
        private val PERIODIC_ATTACK = 1.0 - kotlin.math.sqrt(1.0 - 0.024)
        private val PERIODIC_RELEASE = 1.0 - kotlin.math.sqrt(1.0 - 0.0046)
    }
    init { PitchRange(minRatio, maxRatio) }
    // Preserve the 1600Hz upper bound at the standard 3.5x setting.
    private val maxOutputHz = 1600.0 * maxRatio / 3.5
    private val minOutputPeriod = 48000.0 / maxOutputHz
    // Preserve the previously tested output-frequency floor at >=0.3x.
    // Explicit user-selected ratios below 0.3x may request frequencies under
    // 25 Hz; avoid silently raising those requested notes to 25 Hz.
    // At extreme low ratios the finite PSOLA overlap window can still yield
    // discontinuous or distorted audio: users can raise the minimum setting.
    private val minOutputHz = when {
        minRatio < 0.3 -> 7.0
        minRatio < 0.5 -> 25.0
        else -> 65.0
    }
    private val maxOutputPeriod = 48000.0 / minOutputHz
    private val rate = 48000.0
    private val ringSize = 65536
    private val mask = ringSize - 1
    private var input = FloatArray(ringSize)
    private var sharedInput = false
    private val shortGapLegato = if (enableShortGapLegato) ShortGapLegato(input) else null
    private var latestLegatoRead = -1L
    // Only used by the temporary CEG test; each voice owns its own buffer.
    // Normal single-voice calls still return an independent ShortArray.
    private val reusedChordResult = ShortArray(960)
    // CEG experiment only: the dry/aperiodic contribution which normally gets
    // added inside each of the three shifters. It is exported in 48kHz normalised
    // amplitude so the chord mixer can add only ONE copy of the same dry signal.
    // Each instance owns its buffer; this never allocates in the audio callback.
    internal val chordDryFallback = FloatArray(960)
    private val sum = FloatArray(ringSize)
    private val weight = FloatArray(ringSize)
    // Weighted source periodicity for each output sample. This selects unvoiced
    // fallback WITHOUT changing the post-output VoiceNoiseGate or its settings.
    private val periodicWeight = FloatArray(ringSize)
    private val delay = 8192L
    private var cursor = 0L
    private var nextPulse = Double.NaN
    private var sourceMark = Double.NaN
    private var sourcePeriod = 220.0 // initial estimate ~218Hz
    private var outputHz = 220.0
    // Analyze voicing at output time, ~171ms after microphone input.
    private var voicedHistory = ByteArray(ringSize)
    /** MIDI bank preloads one source history for every voice, including idle slots. */
    internal fun attachSharedInput(samples: FloatArray, voicing: ByteArray) {
        check(cursor == 0L && shortGapLegato == null)
        require(samples.size == ringSize && voicing.size == ringSize)
        input = samples
        voicedHistory = voicing
        sharedInput = true
    }
    internal val sourceReadThrough: Long get() = maxOf(latestLegatoRead, cursor - delay - 1)

    private var voicedMix = 0.0
    private var muteGain = 0.0
    private var periodicMix = 0.0
    private var previousRatio = 1.0

    // Eight reusable Hann windows, indexed by integer radius. The exact same
    // cos() expression and Float rounding are used as in the original loop.
    // Each buffer is preallocated: NO cache-miss allocations in the audio loop.
    private val hannRadii = IntArray(8) { -1 }
    private val hannWindows = Array(8) { FloatArray(3001) }
    private var nextHannSlot = 0

    // One input glottal mark may be reused by several higher-pitched output
    // pulses. Its analysis samples are already 8192 samples in the past and
    // stable in the ring; within one 20-ms block the sourcePeriod is constant.
    // Reusing the *same Double* result avoids re-running normalized correlation
    // without changing its lags, thresholds, or arithmetic/output at all.
    private var lastCoherenceMark = Double.NaN
    private var lastCoherencePeriod = Double.NaN
    private var lastCoherence = 0f

    private fun coherenceAt(center: Double): Float {
        if (center == lastCoherenceMark && sourcePeriod == lastCoherencePeriod) {

            return lastCoherence
        }
        // In the triad test all shifters contain the same delayed input PCM
        // and use the same source period. If a source mark is identical,
        // periodicityNear() is identical and can be calculated only once.
        val shared = sharedCoherence?.lookup(center, sourcePeriod) ?: Double.NaN
        val coherence = if (shared.isNaN()) {
            val calculated = periodicityNear(center).toFloat()
            sharedCoherence?.remember(center, sourcePeriod, calculated)

            calculated
        } else {

            shared.toFloat()
        }
        lastCoherenceMark = center
        lastCoherencePeriod = sourcePeriod
        lastCoherence = coherence
        return coherence
    }

    private fun hannWindow(radius: Int): FloatArray {
        for (i in hannRadii.indices) {
            if (hannRadii[i] == radius) {

                return hannWindows[i]
            }
        }

        val slot = nextHannSlot
        nextHannSlot = (nextHannSlot + 1) and 7
        val window = hannWindows[slot]
        // 1500 is the fixed center of every preallocated 3001-float buffer.
        for (offset in -radius..radius) {
            window[offset + 1500] = (0.5 + 0.5 * cos(PI * offset / radius)).toFloat()
        }
        hannRadii[slot] = radius
        return window
    }

    // Keep a sample-indexed circular history for a matching fixed output delay.
    private fun valueAt(position: Int): Double = input[position and mask].toDouble()

    private fun findMark(expected: Double, period: Double, first: Boolean): Double {
        val halfWidth = (period * if (first) 0.48 else 0.32).roundToInt().coerceIn(8, 320)
        val center = expected.roundToInt()
        if (shortGapLegato != null || sharedInput) latestLegatoRead = maxOf(latestLegatoRead, center.toLong() + halfWidth + 1)
        // Pick a positive peak for phase-consistent glottal-pulse candidates.
        var bestIndex = center
        var best = -Double.MAX_VALUE
        for (offset in -halfWidth..halfWidth) {
            val at = center + offset
            // At least 1ms of input margin on both sides is always available.
            val v = valueAt(at)
            if (v > best) {
                best = v
                bestIndex = at
            }
        }
        if (first) return bestIndex.toDouble()
        // A/B TEST 1: avoid jumping to a more distant harmonic/noise peak.
        // Accept only positive local maxima near the predicted period whose
        // amplitude is at least 85% of the strongest candidate in this window.
        // The fallback remains the original strongest peak.
        var closestIndex = bestIndex
        var closestDistance = kotlin.math.abs(bestIndex - center)
        val minAmplitude = best * 0.70
        for (offset in -halfWidth..halfWidth) {
            val at = center + offset
            val v = valueAt(at)
            if (v >= minAmplitude &&
                v >= valueAt(at - 1) && v >= valueAt(at + 1) &&
                kotlin.math.abs(offset) < closestDistance) {
                closestIndex = at
                closestDistance = kotlin.math.abs(offset)
            }
        }
        return closestIndex.toDouble()
    }

    /** Progress the analysis pulse marks without restarting on every note. */
    private fun sourcePulseNear(sourceTime: Double): Double {
        if (sourceMark.isNaN()) sourceMark = findMark(sourceTime, sourcePeriod, true)
        // sourceTime never runs backwards; track and correct peaks each period.
        var hops = 0
        while (sourceTime > sourceMark + sourcePeriod * 0.52 && hops < 16) {
            sourceMark = findMark(sourceMark + sourcePeriod, sourcePeriod, false)
            hops++
        }
        if (sourceTime < sourceMark - sourcePeriod * 0.55 || hops == 16) {
            sourceMark = findMark(sourceTime, sourcePeriod, true)
        }
        return sourceMark
    }

    /**
     * Actual periodicity around the delayed source mark, independent of the
     * pitch detector's 400ms held F0. A held F0 during a breath must not make
     * random noise sound like a newly pitched voice.
     *
     * Search lags near the estimated period to tolerate pitch glide/vibrato.
     * The samples are already in the 8192-sample input history.
     */
    private fun periodicityNear(center: Double): Double {
        val period = sourcePeriod.coerceIn(48.0, 690.0)
        val minLag = (period * 0.72).roundToInt().coerceAtLeast(36)
        val maxLag = (period * 1.33).roundToInt().coerceAtMost(920)
        val centerSample = center.roundToInt()
        val windowLength = (period * 1.6).roundToInt().coerceIn(128, 850)
        val start = centerSample - windowLength / 2
        // All correlation candidates use exactly the same reference window.
        // Its squared energy (aa) used to be re-calculated for *every* lag.
        // Reuse that scalar across coarse/fine searches, preserving double
        // addition order and all original lag ranges and thresholds.
        val referenceEnergy = referenceEnergy(start, windowLength)
        var best = -1.0
        var bestLag = minLag
        var lag = minLag
        while (lag <= maxLag) {
            val corr = normalizedLagCorrelation(start, windowLength, lag, referenceEnergy)
            if (corr > best) { best = corr; bestLag = lag }
            lag += 8
        }
        val lo = maxOf(minLag, bestLag - 8)
        val hi = minOf(maxLag, bestLag + 8)
        for (fine in lo..hi step 2) {
            best = max(best, normalizedLagCorrelation(start, windowLength, fine, referenceEnergy))
        }
        // Fall back to unpitched original only when autocorrelation says the
        // source is genuinely noise-like. No new threshold in VoiceNoiseGate.
        return ((best - 0.28) / 0.35).coerceIn(0.0, 1.0)
    }

    private fun referenceEnergy(start: Int, window: Int): Double {
        var aa = 0.0
        var k = 0
        while (k < window) {
            val a = valueAt(start + k)
            aa += a * a
            k += 4
        }
        return aa
    }

    private fun normalizedLagCorrelation(start: Int, window: Int, lag: Int,
                                         referenceEnergy: Double): Double {
        var dot = 0.0
        var bb = 0.0
        var k = 0
        while (k < window) {
            val a = valueAt(start + k)
            val b = valueAt(start + k - lag)
            dot += a * b
            bb += b * b
            k += 4
        }
        if (referenceEnergy < 1e-9 || bb < 1e-9) return 0.0
        return dot / kotlin.math.sqrt(referenceEnergy * bb)
    }

    // Use the same radius for scheduling and overlap. At upward shifts the
    // target period bounds the source grain; downward shifts stay unchanged.
    private fun grainRadius(targetPeriod: Double): Double {
        val base = if (inverseMidiGrains) minOf(sourcePeriod, targetPeriod) else sourcePeriod
        return max(base * 1.2, targetPeriod * 0.90).coerceIn(64.0, 1500.0)
    }

    private fun placePulse(synthesisCenter: Double, targetPeriod: Double, now: Long,
                           detectPeriodicity: Boolean) {
        val sourceTime = synthesisCenter - delay

        val mark = sourcePulseNear(sourceTime)
        val analysisCenter = mark + if (inverseMidiGrains && targetPeriod < sourcePeriod)
            sourcePeriod * 0.20 else 0.0

        val coherence = if (detectPeriodicity) coherenceAt(analysisCenter) else 1f

        // Overlap also on downward shifts, when synthesis periods grow longer.
        val radius = grainRadius(targetPeriod).roundToInt()
        val start = synthesisCenter.roundToInt()
        if (shortGapLegato != null || sharedInput) {
            latestLegatoRead = maxOf(latestLegatoRead, analysisCenter.roundToInt().toLong() + maxOf(radius, 426))
        }
        val window = hannWindow(radius)
        for (offset in -radius..radius) {
            val t = start.toLong() + offset
            if (t < now || t > now + 3500) continue
            val x = (analysisCenter + offset).roundToInt()
            val w = window[offset + 1500]
            val idx = t.toInt() and mask
            sum[idx] += valueAt(x).toFloat() * w
            weight[idx] += w
            periodicWeight[idx] += w * coherence
        }

    }

    /** Keep history aligned without synthesizing grains for inactive MIDI parts. */
    internal fun advanceIdle(samples: ShortArray, length: Int, inputOffset: Int,
                             inputFundamentalHz: Double?) {
        require(inputOffset >= 0 && length in 0..samples.size - inputOffset)

        val voiced = inputFundamentalHz?.takeIf { it.isFinite() && it in 70.0..1000.0 }
        if (voiced != null) sourcePeriod += (rate / voiced - sourcePeriod) * 0.16
        for (i in 0 until length) {
            val idx = cursor.toInt() and mask
            if (!sharedInput) {
                input[idx] = samples[inputOffset + i] / 32768.0f
                voicedHistory[idx] = if (voiced != null) 1 else 0
            }
            sum[idx] = 0f
            weight[idx] = 0f
            periodicWeight[idx] = 0f
            muteGain += (0.0 - muteGain) * MUTE_STEP
            cursor++
        }
        sourceMark = Double.NaN
        nextPulse = Double.NaN
        lastCoherenceMark = Double.NaN
        lastCoherencePeriod = Double.NaN
    }

    fun process(
        samples: ShortArray, length: Int, targetRatio: Double,
        mute: Boolean, inputFundamentalHz: Double? = null,
        suppressRawFallback: Boolean = false,
        reuseChordOutput: Boolean = false,
        shareChordDryFallback: Boolean = false,
        inputOffset: Int = 0,
        legatoAllowed: Boolean = false,
        upcomingInputRms: Double = 0.0,
        chordOutput: DoubleArray? = null
    ): ShortArray {
        require(length in 0..samples.size - inputOffset && inputOffset >= 0)
        require(chordOutput == null || length <= chordOutput.size)

        lastCoherenceMark = Double.NaN
        lastCoherencePeriod = Double.NaN
        // Avoid 3 ShortArray allocations per 20ms CEG output frame.
        // C/E/G run on separate instances, so their arrays never alias.
        val result = if (reuseChordOutput && length <= reusedChordResult.size)
            reusedChordResult else ShortArray(length)
        val voiced = inputFundamentalHz?.takeIf { it.isFinite() && it in 70.0..1000.0 }
        val clampedRatio = if (targetRatio.isFinite()) targetRatio.coerceIn(minRatio, maxRatio) else previousRatio
        previousRatio = clampedRatio
        if (voiced != null) {
            val period = rate / voiced
            sourcePeriod += (period - sourcePeriod) * 0.16
        }
        val wantedHz = ((voiced ?: (rate / sourcePeriod)) * clampedRatio)
            .coerceIn(minOutputHz, maxOutputHz)

        // Preload the current frame only in the single-voice experiment.
        // The existing source delay permits repair before any grain reads it.
        val legato = shortGapLegato
        if (legato != null) {

            for (i in 0 until length) {
                val idx = (cursor + i).toInt() and mask
                input[idx] = samples[inputOffset + i] / 32768.0f
                voicedHistory[idx] = if (voiced != null) 1 else 0
            }
            legato.inspect(cursor, length, voiced, upcomingInputRms,
                maxOf(latestLegatoRead, cursor - delay - 1), voicedHistory, legatoAllowed && !mute)

        }
        for (i in 0 until length) {
            val t = cursor
            val writeIndex = t.toInt() and mask
            if (legato == null && !sharedInput) {
                input[writeIndex] = samples[inputOffset + i] / 32768.0f
                voicedHistory[writeIndex] = if (voiced != null) 1 else 0
            }

            // Smooth note changes without resetting pulse phase. ~12ms time constant.
            outputHz += (wantedHz - outputHz) * PITCH_STEP
            // Align pitch confidence with the output, not the current input.
            val alignedVoiced = t >= delay &&
                voicedHistory[((t - delay).toInt() and mask)].toInt() != 0
            voicedMix += ((if (alignedVoiced) 1.0 else 0.0) - voicedMix) * VOICED_STEP
            muteGain += ((if (mute) 0.0 else 1.0) - muteGain) * MUTE_STEP

            val usable = t > delay + 2400
            if (usable) {
                if (nextPulse.isNaN()) nextPulse = t.toDouble() + 256.0
                val periodOut = (rate / outputHz).coerceIn(minOutputPeriod, maxOutputPeriod)
                val radius = grainRadius(periodOut)
                // Schedule each grain early enough for its left edge to be available.
                var scheduled = 0
                while (nextPulse <= t + radius && scheduled < 4) {
                    placePulse(nextPulse, periodOut, t, suppressRawFallback)
                    nextPulse += periodOut
                    scheduled++
                }
            }
            val idx = t.toInt() and mask
            val produced = if (weight[idx] > 1e-5f) {
                // Overlap experiment 02: denominator floor 0.75 only for
                // an upward target ratio. Preserve legacy normalization below unity.
                val w = weight[idx]
                val denominator = if (inverseMidiGrains && clampedRatio > 1.0)
                    maxOf(w, 0.75f) else w
                sum[idx] / denominator
            } else 0f
            val coherence = if (weight[idx] > 1e-5f)
                (periodicWeight[idx] / weight[idx]).coerceIn(0f, 1f).toDouble() else 0.0
            // Fast return to voiced synthesis (~1.7ms) avoids leaking the
            // original pitch at voice onset. Slower exit (~9ms) prevents clicks.
            val changeRate = if (coherence > periodicMix) PERIODIC_ATTACK else PERIODIC_RELEASE
            periodicMix += (coherence - periodicMix) * changeRate
            // Natural Voice Priority OFF: shift periodic/voiced source only.
            // Noise-like source is delayed without a pitch shift so it cannot
            // turn into periodic whistle noise. Do not blend dry voiced speech:
            // that would introduce a second (original-pitch) voice.
            // The post-output VoiceNoiseGate keeps its existing settings.
            val mixed = if (suppressRawFallback) {
                // Aperiodic input (breath, fricatives, silence) must not be
                // tiled into a flute-like periodic output by PSOLA. Preserve
                // it as time-aligned dry sound; voiced signal remains shifted.
                val dry = if (usable && t >= delay) valueAt((t - delay).toInt()) else 0.0
                // Match the approximate unvoiced energy of the previous wet
                // output to avoid making the silent tail suddenly louder.
                val unpitchedLevel = 0.85 / kotlin.math.sqrt(max(1.0, clampedRatio))
                val dryPart = dry * unpitchedLevel * (1.0 - periodicMix)
                if (shareChordDryFallback) {
                    // Include the exact existing mute/voice gain so the shared
                    // dry contribution uses the same scale as the wet samples.
                    // Do not change synthesis, smoothing or voice-gate settings.
                    chordDryFallback[i] = (dryPart * muteGain * 0.90).toFloat()
                    produced * periodicMix
                } else {
                    produced * periodicMix + dryPart
                }
            } else {
                // Preserve the previous optional original-voice behaviour
                // when Natural Voice Priority / Original Monitor is enabled.
                val dry = if (t >= delay) valueAt((t - delay).toInt()) else 0.0
                produced * voicedMix + dry * (1.0 - voicedMix)
            }
            val out = mixed * muteGain * 0.90
            if (chordOutput != null) {
                chordOutput[i] = out * 32767.0
            } else {
                result[i] = (out.coerceIn(-1.0, 1.0) * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            sum[idx] = 0f
            weight[idx] = 0f
            periodicWeight[idx] = 0f
            cursor++
        }
        return result
    }
}
