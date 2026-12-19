package org.example.voicepitchlooper

import kotlin.math.sqrt

/** Lightweight YIN-like fundamental frequency detector, 12kHz analysis, about 85ms window. */
class PitchDetector(
    private val downsampleFactor: Int = 2,
    private val minHz: Double = 70.0,
    private val maxHz: Double = 1000.0,
    private val analysisRate: Double = 12_000.0,
    private val minRms: Double = 0.006,
    private val yinThreshold: Double = 0.17,
    private val yinFallbackThreshold: Double = 0.25,
    private val analysisWindowSize: Int = (1024 * analysisRate / 12_000.0).toInt(),
    private val octaveCorrection: Boolean = false,
    private val gameOctaveGuard: Boolean = false
) {
    init {
        require(downsampleFactor == 1 || downsampleFactor == 2 || downsampleFactor == 4)
        require(minHz in 30.0..70.0 && maxHz in 1000.0..2100.0)
        require(analysisRate == 12_000.0 || analysisRate == 24_000.0 || analysisRate == 48_000.0)
        require(analysisWindowSize > (analysisRate / minHz).toInt())
        require(minRms > 0.0 && yinThreshold in 0.0..yinFallbackThreshold && yinFallbackThreshold < 1.0)
    }
    private val windowSize = analysisWindowSize
    private val ring = FloatArray(windowSize * 2)
    private var next = 0
    private var filled = 0
    private var accumulator = 0.0f
    private var decimationCounter = 0
    private val window = FloatArray(windowSize)
    private val minLag = (analysisRate / maxHz).toInt()
    private val maxLag = (analysisRate / minHz).toInt()
    private val yin = DoubleArray(maxLag + 1)

    fun push(samples: ShortArray, length: Int, offset: Int = 0) {
        for (n in offset until offset + length) {
            accumulator += samples[n] / 32768.0f
            decimationCounter++
            if (decimationCounter == downsampleFactor) {
                ring[next] = accumulator / downsampleFactor
                next = (next + 1) % ring.size
                filled = (filled + 1).coerceAtMost(ring.size)
                accumulator = 0.0f
                decimationCounter = 0
            }
        }
    }

    private var gamePreviousHz: Double? = null
    private var gameStableFrames = 0
    private fun hannWeights(seconds: Double) : DoubleArray {
        val n = if (gameOctaveGuard) minOf(windowSize, (analysisRate * seconds).toInt()) else 0
        return DoubleArray(n) { 0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * it / (n - 1)) }
    }
    private val hann24 = hannWeights(0.024)
    private val hann40 = hannWeights(0.040)
    private val hann48 = hannWeights(0.048)
    private val gameSpectrumWindow = if (gameOctaveGuard) DoubleArray(windowSize) else DoubleArray(0)

    fun detect(): Double? = detectInternal(false)

    // Player only: YIN with its double-period check. Rest lookahead and
    // score-based octave matching run downstream in StaffGamePitchCapture.
    internal fun detectForPlay(): Double? = detectInternal(true)

    private fun detectInternal(play: Boolean): Double? {
        if (filled < windowSize) return null
        var sumSquares = 0.0
        for (i in 0 until windowSize) {
            val value = ring[(next - windowSize + i + ring.size) % ring.size]
            window[i] = value
            sumSquares += value * value
        }
        if (sqrt(sumSquares / windowSize) < minRms) {
            if (gameOctaveGuard) resetGameOctaveGuard()
            return null
        }

        if (octaveCorrection) {
            if (!gameOctaveGuard) return detectStaffPitch()
            val hz = guardGameOctave(play)
            return if (play) hz else confirmGamePitch(hz)
        }

        val compareLength = windowSize - maxLag
        yin[0] = 1.0
        var sumDifferences = 0.0
        var candidate = -1
        var bestLag = -1
        var bestValue = Double.POSITIVE_INFINITY
        for (lag in 1..maxLag) {
            var difference = 0.0
            for (j in 0 until compareLength) {
                val delta = (window[j] - window[j + lag]).toDouble()
                difference += delta * delta
            }
            sumDifferences += difference
            val normalized = if (sumDifferences <= 1e-12) 1.0
                             else difference * lag / sumDifferences
            yin[lag] = normalized
            if (lag < minLag) continue
            if (normalized < bestValue) { bestLag = lag; bestValue = normalized }
            if (candidate < 0 && normalized < yinThreshold) candidate = lag
            if (candidate >= 0 && lag > candidate && normalized > yin[lag - 1]) {
                candidate = lag - 1
                break
            }
        }
        val lag = if (candidate >= minLag) candidate
                  else if (bestValue < yinFallbackThreshold) bestLag else -1
        if (lag < minLag) return null
        val a = yin[(lag - 1).coerceAtLeast(1)]
        val b = yin[lag]
        val c = yin[(lag + 1).coerceAtMost(maxLag)]
        val denom = a - 2.0 * b + c
        val correction = if (kotlin.math.abs(denom) < 1e-9) 0.0
                         else ((a - c) / (2.0 * denom)).coerceIn(-1.0, 1.0)
        val hz = analysisRate / (lag + correction)
        return hz.takeIf { it in minHz..maxHz }
    }
    private var acceptedPitch: Double? = null
    private var pendingPitch: Double? = null

    private fun confirmGamePitch(hz: Double?): Double? {
        if (hz == null) {
            resetGameOctaveGuard()
            return null
        }
        val previous = acceptedPitch
        val fallingOctave = previous != null && hz / previous in 0.43..0.58
        val repeated = pendingPitch?.let { hz / it in 0.89..1.12 } == true
        // An 85 ms window can still contain the attack after it has ended.
        // Check for a clean shorter period at the very end of the frame.
        if ((previous == null || fallingOctave) && hz * 2 <= maxHz) {
            val n = minOf(windowSize, (analysisRate * 0.024).toInt())
            if (n * hz >= 2.5 * analysisRate) {
                val shorter = staffFrequencyError(windowSize - n, n, hz * 2)
                val longer = staffFrequencyError(windowSize - n, n, hz)
                if (shorter < 0.055 && shorter <= longer + 0.008 &&
                    staffFrequencyError(windowSize - n, n, hz * 4) > 0.20) {
                    acceptedPitch = hz * 2
                    gamePreviousHz = hz * 2
                    gameStableFrames = 1
                    pendingPitch = null
                    return hz * 2
                }
            }
        }
        if (!repeated && (previous == null || fallingOctave)) {
            // Trust an attack immediately only when both recent windows
            // show a clean period that cannot be explained by half a period.
            fun resolved(ms: Double): Boolean {
                val n = minOf(windowSize, (analysisRate * ms).toInt())
                if (n * hz < 3 * analysisRate) return false
                val own = staffFrequencyError(windowSize - n, n, hz)
                return own < 0.07 &&
                    staffFrequencyError(windowSize - n, n, hz * 2) > own + 0.16
            }
            if (fallingOctave || !resolved(0.040) || !resolved(0.024)) {
                gamePreviousHz = null
                gameStableFrames = 0
                pendingPitch = hz
                return null
            }
        }
        acceptedPitch = hz
        pendingPitch = null
        return hz
    }

    private fun resetGameOctaveGuard() {
        pendingPitch = null
        acceptedPitch = null
        gamePreviousHz = null
        gameStableFrames = 0
    }

    // Only for continuous game capture, never for beat-quantized recording.
    // A previous pitch is not a target note: it is usable only when the
    // current waveform still supports the corresponding octave.
    private fun onsetHasLowerPeriod(low: Double): Boolean {
        // Focus on the newest samples when the long window includes silence.
        if (low < 150.0) return false
        val size = minOf(windowSize, (analysisRate * 0.024).toInt())
        val start = windowSize - size
        var energy = 0.0
        var weightSum = 0.0
        for (i in 0 until size) {
            val w = hann24[i]
            val v = window[start + i].toDouble()
            gameSpectrumWindow[i] = w * v
            weightSum += w
            energy += w * v * v
        }
        energy /= weightSum
        if (energy < minRms * minRms) return false
        val lower = gameSpectralPower(size, low, weightSum)
        val upper = gameSpectralPower(size, low * 2, weightSum)
        return upper > energy * 0.55 && lower > energy * 0.018 &&
            staffFrequencyError(start, size, low) < 0.30
    }

    // The waveform of a rough voice may repeat only every N cycles.
    // Independently test whether the previous harmonic series continues.
    private fun continuingSeries(prior: Double, onset: Boolean = false): Double? {
        val n = minOf(windowSize, (analysisRate * 0.048).toInt())
        if ((!onset && prior * n / analysisRate < 8) || prior * 4.3 >= analysisRate / 2) return null
        var sum = 0.0
        var energy = 0.0
        for (i in 0 until n) {
            val w = hann48[i]
            val v = window[windowSize - n + i].toDouble()
            gameSpectrumWindow[i] = v * w
            energy += w * v * v
            sum += w
        }
        energy /= sum
        if (energy < minRms * minRms) return null
        fun power(f: Double) = gameSpectralPower(n, f, sum) / energy
        val step = analysisRate / n * 0.5
        var peak = prior
        var best = power(prior)
        // Without a reliable preceding frame, compare integer multiples
        // of the measured frequency against the actual spectral peak.
        if (onset) {
            for (factor in 2..12) {
                val candidate = prior * factor
                if (candidate > minOf(maxHz, analysisRate / 9)) break
                if (candidate * n / analysisRate < 7.5) continue
                val p = power(candidate)
                if (p > best) { peak = candidate; best = p }
            }
            if (peak == prior) return null
        }
        val center = peak
        for (k in -2..2) {
            val f = center + k * step
            val p = power(f)
            if (p > best) { best = p; peak = f }
        }
        if (best < 0.21) return null
        val hz = peak + step * interpolate(-power(peak-step), -best, -power(peak+step))
        if (hz !in minHz..maxHz || kotlin.math.abs(kotlin.math.log2(hz / center)) > 0.09) return null
        // Veto a genuine lower note, even with a strong second harmonic.
        for (d in 2..6) {
            if (power(hz / d) > 0.012) return null
        }
        if (power(hz * 1.5) > 0.03) return null
        val second = power(hz * 2)
        val third = power(hz * 3)
        val fourth = power(hz * 4)
        if (second < 0.018 || maxOf(third, fourth) < 0.025 ||
            best + second + third + fourth < 0.38) return null
        return hz
    }

    private fun guardGameOctave(play: Boolean): Double? {

        // Reject stale estimates after release and onsets too short to
        // distinguish the octave. Never count these frames as voiced.
        val slice = (analysisRate * 0.008).toInt().coerceIn(1, windowSize / 3)
        fun audible(end: Int): Boolean {
            var power = 0.0
            for (i in end - slice until end) power += window[i].toDouble() * window[i]
            return power >= slice * minRms * minRms
        }
        if (!audible(windowSize) ||
            (gamePreviousHz == null && !audible(windowSize - 2 * slice))) {
            resetGameOctaveGuard()
            return null
        }
        val estimate = if (play) staffWindowPitch(0, windowSize, yinThreshold, yinFallbackThreshold)
            else detectStaffPitch()
        val last = gamePreviousHz
        if (!play && last != null && (estimate == null || estimate < last * 0.6)) {
            val continued = continuingSeries(last)
            if (continued != null) {
                gamePreviousHz = continued
                gameStableFrames = minOf(2, gameStableFrames + 1)
                return continued
            }
        }
        if (estimate == null) { resetGameOctaveGuard(); return null }
        // Reject short-period matches to broadband consonants. At high
        // pitches require a resolved fundamental or second harmonic.
        if (estimate >= 1000.0) {
            val count = minOf(windowSize, (analysisRate * 0.024).toInt())
            var power = 0.0
            var weights = 0.0
            for (i in 0 until count) {
                val w = hann24[i]
                val sample = window[windowSize - count + i].toDouble()
                gameSpectrumWindow[i] = sample * w
                weights += w
                power += w * sample * sample
            }
            if (gameSpectralPower(count, estimate, weights) +
                gameSpectralPower(count, 2.0 * estimate, weights) < 0.04 * power / weights) {
                resetGameOctaveGuard()
                return null
            }
        }
        if (play) {
            gamePreviousHz = estimate // Used only by the voice activity gate.
            return estimate
        }
        // A dominant second harmonic can win YIN before a stable prior exists.
        // Require both a better doubled period and independent odd harmonics
        // in the latest voiced segment. Never infer pitch from the score.
        val half = estimate * 0.5
        val size = minOf(windowSize, (analysisRate * 0.040).toInt())
        val start = windowSize - size
        val onset = gameStableFrames < 2
        val raw = if (half >= maxOf(90.0, minHz) &&
            (onset || staffFrequencyError(start, size, half) + 0.018 <
                staffFrequencyError(start, size, estimate)) &&
            (gameOctaveSpectrum(estimate, half, 1) > 0 ||
                (onset && onsetHasLowerPeriod(half)))) half else estimate
        if (gameStableFrames < 2 && raw < maxHz / 2) {
            val candidate = continuingSeries(raw, onset = true)
            if (candidate != null) {
                gamePreviousHz = candidate
                gameStableFrames = 1
                return candidate
            }
        }
        val prior = gamePreviousHz
        if (prior != null && raw < prior * 0.6) {
            // The octave guard can itself halve an otherwise correct estimate.
            if (estimate >= prior * 0.6) {
                val confirmed = continuingSeries(prior)
                if (confirmed != null) {
                    gamePreviousHz = confirmed
                    return confirmed
                }
            }
            // Avoid reporting a stale lower period as the voice dies away.
            var recent = 0.0
            var previous = 0.0
            for (i in maxOf(windowSize - slice, 5 * slice) until windowSize) {
                recent += window[i].toDouble() * window[i]
                previous += window[i - 5 * slice].toDouble() * window[i - 5 * slice]
            }
            if (6 * slice <= windowSize && recent < previous * 0.12) {
                resetGameOctaveGuard()
                return null
            }
        }
        if (prior != null && (gameStableFrames >= 2 || raw < prior * 0.55)) {
            val distance = 12.0 * kotlin.math.log2(raw / prior)
            val octaves = kotlin.math.round(distance / 12.0).toInt()
            if (kotlin.math.abs(octaves) in 1..2 && kotlin.math.abs(distance - 12.0 * octaves) <= 1.0) {
                val alternate = raw / Math.pow(2.0, octaves.toDouble())
                if (alternate in minHz..maxHz) {
                    // Keep the previous register when harmonics and period
                    // support it, even across a prolonged dominant second harmonic.
                    // Pass other jumps through immediately, without waiting for future frames.
                    val evidence = gameOctaveSpectrum(raw, alternate, octaves)
                    // Allow just one uncertain downward frame. A second
                    // estimate must stand on its own, even during a real leap.
                    if (gameStableFrames >= 2 && evidence == 0 && octaves == -1 &&
                        staffFrequencyError(0, windowSize, raw) > 0.18 &&
                        staffFrequencyError(0, windowSize, alternate) <= 0.32) {
                        gameStableFrames = 1
                        gamePreviousHz = alternate
                        return alternate
                    }
                    if (evidence > 0) {
                        gamePreviousHz = alternate
                        return alternate
                    }
                }
            }
        }
        gameStableFrames = if (prior != null && kotlin.math.abs(12.0 * kotlin.math.log2(raw / prior)) <= 1.0)
            minOf(2, gameStableFrames + 1) else 1
        gamePreviousHz = raw
        return raw
    }

    // Training only. +1: alternate supported; -1: raw supported; 0: uncertain.
    // A high fundamental has no lines at the lower candidate's harmonics
    // that are not integer multiples of the high fundamental. Conversely,
    // those lines (especially odd harmonics) can establish a lower period.
    // Use recent audio rather than the whole 85ms window to avoid retaining
    // old harmonics when the singer really changes octave.
    private fun gameOctaveSpectrum(raw: Double, alternate: Double, octaves: Int): Int {
        val low = minOf(raw, alternate)
        val high = maxOf(raw, alternate)
        val multiple = if (kotlin.math.abs(octaves) == 2) 4 else 2
        val size = maxOf((analysisRate * 0.040).toInt(),
            kotlin.math.ceil(3.5 * analysisRate / low).toInt())
        // Very low notes need a longer window; pass the estimate through
        // rather than trusting a poorly resolved spectrum.
        if (size > minOf(windowSize, (analysisRate * 0.060).toInt())) return 0
        val start = windowSize - size
        var mean = 0.0
        var weightSum = 0.0
        for (i in 0 until size) {
            val weight = if (size == hann40.size) hann40[i] else 0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * i / (size - 1))
            gameSpectrumWindow[i] = weight
            weightSum += weight
            mean += weight * window[start + i]
        }
        mean /= weightSum
        var energy = 0.0
        for (i in 0 until size) {
            val value = window[start + i] - mean
            val weight = gameSpectrumWindow[i]
            energy += weight * value * value
            gameSpectrumWindow[i] = weight * value
        }
        energy /= weightSum
        if (energy < minRms * minRms) return 0
        val maxHarmonic = minOf(16, (minOf(6000.0, analysisRate * 0.40) / low).toInt())
        if (maxHarmonic < multiple) return 0
        var lowerOdd = 0.0
        var upperFundamental = 0.0
        var strongUpperPartials = 0
        var shared = 0.0
        var exclusive = 0.0
        var odd = 0.0
        for (n in 1..maxHarmonic) {
            val frequency = low * n
            // Small frequency tolerance for interpolated YIN estimates and
            // vibrato. Never probe close to the neighboring harmonic.
            val offset = minOf(low * 0.18, frequency * 0.015)
            val power = maxOf(gameSpectralPower(size, frequency, weightSum),
                gameSpectralPower(size, frequency - offset, weightSum),
                gameSpectralPower(size, frequency + offset, weightSum))
            if (multiple == 2) {
                if (n <= 7 && n % 2 == 1) lowerOdd += power
                if (n == 2) upperFundamental = power
                if (n in 4..12 && n % 2 == 0 && power >= energy * 0.015)
                    strongUpperPartials++
            }
            if (n % multiple == 0) shared += power else {
                exclusive += power
                if (n % 2 != 0) odd += power
            }
        }
        val observed = shared + exclusive
        // A formant can make the fifth or sixth harmonic dominate.
        // Require several harmonics of the higher pitch, and reject this
        // interpretation if the lower note has distinct low odd partials.
        if (multiple == 2 && upperFundamental >= energy * 0.10 &&
            strongUpperPartials >= 3 && shared >= energy * 0.60 &&
            lowerOdd < energy * 0.012 && exclusive < observed * 0.20) {
            return if (octaves < 0) 1 else 0
        }
        // Period doubling can add strong upper odd partials while the
        // original harmonic series remains dominant. Check the first
        // three harmonics together before committing to a lower register.
        if (multiple == 2 && maxHarmonic >= 6 && shared > energy * 0.68 &&
            gameSpectralPower(size, low, weightSum) < energy * 0.003 &&
            gameSpectralPower(size, low * 3, weightSum) < energy * 0.025 &&
            gameSpectralPower(size, high, weightSum) > energy * 0.24 &&
            gameSpectralPower(size, high * 2, weightSum) > energy * 0.07 &&
            gameSpectralPower(size, high * 3, weightSum) > energy * 0.06) {
            return if (octaves < 0) 1 else 0
        }
        // A brief subharmonic can appear mainly in the upper partials.
        // Keep the established note only if its first and third harmonics
        // remain strong and the proposed low fundamental is nearly absent.
        if (octaves == -1 && low >= 60.0 && maxHarmonic >= 6 &&
            gameSpectralPower(size, low, weightSum) < energy * 0.004 &&
            gameSpectralPower(size, high, weightSum) > energy * (if (exclusive < observed * 0.04) 0.10 else 0.18) &&
            gameSpectralPower(size, high * 3, weightSum) > energy * 0.08 &&
            exclusive < observed * 0.16 && staffFrequencyError(start, size, high) < 0.4) return 1
        if (gamePreviousHz == null && octaves == 1 && low >= 150.0 &&
            gameSpectralPower(size, low, weightSum) > energy * 0.016 &&
            shared > energy * 0.42 && staffFrequencyError(start, size, low) <
                staffFrequencyError(start, size, high)) return 1
        if (observed < energy * 0.55) return 0 // noise / unmodelled harmonics
        val lowError = staffFrequencyError(start, size, low)
        val highError = staffFrequencyError(start, size, high)
        // A strong odd component can identify the lower register even
        // during the amplitude ramp before the period error settles.
        if (gamePreviousHz == null && octaves == 1 && odd > observed * 0.12 &&
            lowError < 0.35 && highError > lowError + 0.08) return 1
        if (octaves == -1 && exclusive < observed * 0.01 &&
            shared > energy * 0.60 && highError < 0.34 && highError < lowError + 0.12) return 1
        val supportsLow = exclusive >= observed * 0.012 && odd >= observed * 0.006 &&
            lowError <= 0.18 && highError >= lowError + 0.006
        val supportsHigh = exclusive <= observed * 0.012 && shared >= energy * 0.65 &&
            highError <= 0.08
        return when {
            supportsLow -> if (octaves > 0) 1 else if (exclusive >= observed * 0.08 &&
                odd >= observed * 0.025 && highError >= lowError + 0.025) -1 else 0
            // Absence of lower harmonics alone cannot distinguish a true
            // upward note from a lower note with temporarily weak odd harmonics.
            // Do not veto the established guard on that evidence alone.
            supportsHigh && octaves < 0 -> 1
            else -> 0
        }
    }

    // Hann-windowed narrow-band DFT (Goertzel). Called only for octave jumps;
    // no FFT allocation, and no change to the usual YIN analysis path.
    private fun gameSpectralPower(size: Int, hz: Double, weightSum: Double): Double {
        val coefficient = 2.0 * kotlin.math.cos(2.0 * Math.PI * hz / analysisRate)
        var previous = 0.0
        var previous2 = 0.0
        for (i in 0 until size) {
            val current = gameSpectrumWindow[i] + coefficient * previous - previous2
            previous2 = previous
            previous = current
        }
        return 2.0 * (previous * previous + previous2 * previous2 -
            coefficient * previous * previous2).coerceAtLeast(0.0) / (weightSum * weightSum)
    }

    /** Evaluate the last detected cell only; never changes the game guard or detector state.
     * Call immediately after detect(), with its non-null result. A different
     * octave is considered only when the current waveform supports it.
     */
    internal fun recordingOctaveAlternative(raw: Double, prior: Double): Double? {
        if (!octaveCorrection || filled < windowSize || !raw.isFinite() || !prior.isFinite() ||
            raw !in minHz..maxHz || prior !in minHz..maxHz) return null
        val distance = 12.0 * kotlin.math.log2(raw / prior)
        val octaves = kotlin.math.round(distance / 12.0).toInt()
        if (kotlin.math.abs(octaves) !in 1..2 || kotlin.math.abs(distance - 12.0 * octaves) > 1.0) return null
        val alternate = raw / Math.pow(2.0, octaves.toDouble())
        if (alternate !in minHz..maxHz) return null
        // Require at least two periods of both candidates inside this cell.
        if (windowSize * minOf(raw, alternate) / analysisRate < 2.0) return null
        val rawError = staffFrequencyError(0, windowSize, raw)
        val alternateError = staffFrequencyError(0, windowSize, alternate)
        // Same period-error evidence as the successful game guard. For
        // downward raw jumps, be stricter: a genuine low note can have a
        // strong second harmonic, and a short real octave note must survive.
        val ambiguous = if (octaves > 0) {
            alternateError <= 0.36 && alternateError <= rawError + 0.035 &&
                (rawError > 0.10 || rawError - alternateError > 0.025)
        } else {
            alternateError <= 0.20 && alternateError <= rawError + 0.025
        }
        if (!ambiguous) return null
        // A grid boundary may split a real octave note. Inspect local pieces
        // as a veto: a clean raw period in any piece is not a false octave.
        val local = windowSize / 3
        if (local * minOf(raw, alternate) / analysisRate >= 2.0) {
            for (part in 0..2) {
                val start = if (part == 2) windowSize - local else part * local
                val r = staffFrequencyError(start, local, raw)
                val a = staffFrequencyError(start, local, alternate)
                if (r <= 0.065 && (if (octaves > 0) r - a <= 0.018 else a > r + 0.06)) return null
            }
        }
        return alternate
    }

    // Staff-only: use all overlapping samples for each lag, rather than a
    // fixed short reference at the beginning. A transient should not appear
    // periodic just because it matches a different portion of the cell.
    private fun detectStaffPitch(): Double? {
        val pitch = detectStaffPitchBase()
        if (pitch != null && (pitch >= 110.0 || staffFrequencyError(0, windowSize, pitch) <= 0.08)) return pitch
        // Only rescue failed or suspicious long-period estimates. No changes to
        // already accepted normal/high notes, or a well-supported low period.
        val step = (analysisRate * 0.005).toInt()
        val short = (analysisRate * 0.025).toInt()
        val longer = (analysisRate * 0.030).toInt()
        val votes = ArrayList<Pair<Int, Double>>()
        var start = 0
        while (start + short <= windowSize) {
            val hz = staffWindowPitch(start, short, 0.16, 0.22)
            if (hz != null && hz * short / analysisRate >= 3.5 && (pitch == null || hz > pitch * 1.7)) {
                val error = staffFrequencyError(start, short, hz)
                val corroborated = if (start + longer <= windowSize) {
                    val other = staffWindowPitch(start, longer, 0.16, 0.22)
                    other != null && kotlin.math.abs(12.0 * kotlin.math.log2(hz / other)) < 0.35 &&
                        staffFrequencyError(start, longer, other) <= 0.12
                } else false
                if (error <= 0.055 && corroborated) return hz
                // For a dubious low result, require matching independently
                // shifted local estimates, not just a single short-window vote.
                if (error <= 0.16 && pitch != null) {
                    val previous = votes.firstOrNull { (at, prior) ->
                        start - at >= 2 * step && kotlin.math.abs(12.0 * kotlin.math.log2(hz / prior)) < 0.35
                    }
                    if (previous != null) return previous.second
                    votes.add(start to hz)
                }
            }
            start += step
        }
        return pitch
    }

    private fun detectStaffPitchBase(): Double? {
        val full = staffWindowPitch(0, windowSize, yinThreshold, yinFallbackThreshold)
        val onsetSize = (analysisRate * 0.040).toInt()
        // Only trust a local onset estimate if multiple periods are observable
        // and it explains the beginning better than the full-cell candidate.
        if (windowSize >= onsetSize + (analysisRate * 0.015).toInt() &&
            (full == null || staffFrequencyError(0, windowSize, full) > 0.035)) {
            val early = staffWindowPitch(0, onsetSize, 0.16, 0.22)
            if (early != null && early * onsetSize / analysisRate >= 4.5) {
                val own = staffFrequencyError(0, onsetSize, early)
                val startSize = (analysisRate * 0.028).toInt()
                val startError = staffFrequencyError(0, startSize, early)
                if (own <= 0.075 && startError <= 0.085 &&
                    (full == null || (kotlin.math.abs(12.0 * kotlin.math.log2(early / full)) >= 0.55 &&
                        staffFrequencyError(0, onsetSize, full) >= own + 0.055 &&
                        staffFrequencyError(0, startSize, full) >= startError + 0.045))) return early
            }
        }
        val localSize = (analysisRate * 0.045).toInt()
        if (windowSize < localSize || (full != null && full >= 110.0)) return full
        if (full != null && staffPeriodError(0, windowSize,
                kotlin.math.round(analysisRate / full).toInt()) <= 0.04) return full
        // Only inspect the original start window, never the adjacent cell.
        // If full-window detection failed, use the first reliable estimate.
        // If it found a suspicious low period, require two local estimates
        // to agree before preferring a substantially higher frequency.
        val step = (analysisRate * 0.010).toInt()
        val estimates = ArrayList<Double>(4)
        var start = 0
        while (start + localSize <= windowSize) {
            val hz = staffWindowPitch(start, localSize, 0.16, 0.22)
            if (hz != null) {
                if (full == null) return hz
                if (hz > full * 1.7) {
                    val earlier = estimates.firstOrNull {
                        kotlin.math.abs(12.0 * kotlin.math.log2(hz / it)) < 0.5
                    }
                    if (earlier != null) return earlier
                    estimates.add(hz)
                }
            }
            start += step
        }
        return full
    }

    private fun staffFrequencyError(start: Int, size: Int, hz: Double): Double {
        val period = analysisRate / hz
        val lag = kotlin.math.round(period).toInt()
        val a = staffPeriodError(start, size, lag - 1)
        val b = staffPeriodError(start, size, lag)
        val c = staffPeriodError(start, size, lag + 1)
        if (!a.isFinite() || !b.isFinite() || !c.isFinite()) return b
        val shift = period - lag
        return (b + (c - a) * shift / 2.0 + (a - 2.0 * b + c) * shift * shift / 2.0).coerceAtLeast(0.0)
    }

    private fun staffWindowPitch(start: Int, size: Int, threshold: Double, fallback: Double): Double? {
        var energy = 0.0
        for (j in start until start + size) energy += window[j].toDouble() * window[j]
        if (sqrt(energy / size) < minRms) return null
        val limit = minOf(maxLag, size / 2)
        if (limit <= minLag + 1) return null
        yin[0] = 1.0
        var runningDiff = 0.0
        var candidate = -1
        var bestLag = -1
        var bestValue = Double.POSITIVE_INFINITY
        for (lag in 1..limit) {
            var difference = 0.0
            val length = size - lag
            // Independent sums avoid one long dependency chain. At 2:1
            // decimation the PCM differences are exact multiples of 1/65536.
            var j = start
            val end = start + length
            if (gameOctaveGuard && downsampleFactor == 2) {
                var b = 0.0
                var c = 0.0
                var d = 0.0
                while (j <= end - 4) {
                    val k = j + lag
                    val x0 = (window[j] - window[k]).toDouble()
                    val x1 = (window[j+1] - window[k+1]).toDouble()
                    val x2 = (window[j+2] - window[k+2]).toDouble()
                    val x3 = (window[j+3] - window[k+3]).toDouble()
                    difference += x0 * x0
                    b += x1 * x1
                    c += x2 * x2
                    d += x3 * x3
                    j += 4
                }
                difference += b + c + d
            }
            while (j < end) {
                val delta = (window[j] - window[j + lag]).toDouble()
                difference += delta * delta
                j++
            }
            difference /= length
            runningDiff += difference
            val value = if (runningDiff <= 1e-15) 1.0 else difference * lag / runningDiff
            yin[lag] = value
            if (lag < minLag) continue
            if (value < bestValue) { bestLag = lag; bestValue = value }
            if (candidate < 0 && value < threshold) candidate = lag
            if (candidate >= 0 && lag > candidate && value > yin[lag - 1]) {
                candidate = lag - 1
                break
            }
        }
        val lag = if (candidate >= minLag) candidate else if (bestValue < fallback) bestLag else -1
        if (lag < minLag) return null
        val center = staffPeriodError(start, size, lag)
        val left = staffPeriodError(start, size, lag - 1)
        val right = staffPeriodError(start, size, lag + 1)
        val curvature = left - 2.0 * center + right
        val shift = if (curvature > 1e-9) ((left - right) / (2.0 * curvature)).coerceIn(-1.0, 1.0) else 0.0
        val firstError = (center + (right - left) * shift / 2.0 + curvature * shift * shift / 2.0).coerceAtLeast(0.0)
        // Preserve the existing second-harmonic correction, but validate it
        // on the full overlap of the selected (sub)window.
        val target = lag * 2
        if (target <= limit && firstError >= 0.012) {
            val radius = maxOf(2, (target * 0.04).toInt())
            var best = -1
            var error = Double.POSITIVE_INFINITY
            for (k in maxOf(minLag, target - radius)..minOf(limit - 1, target + radius)) {
                val e = staffPeriodError(start, size, k)
                if (e < error) { best = k; error = e }
            }
            if (best >= 0 && error <= 0.15 && error <= firstError * 0.55 && firstError - error >= 0.012) {
                val a = staffPeriodError(start, size, best - 1)
                val c = staffPeriodError(start, size, best + 1)
                val correction = interpolate(a, error, c)
                val hz = analysisRate / (best + correction)
                if (hz in minHz..maxHz) return hz
            }
        }
        if (center > 0.30) return null
        val correction = if (lag == limit) 0.0 else interpolate(yin[lag - 1], yin[lag], yin[lag + 1])
        val hz = analysisRate / (lag + correction)
        return hz.takeIf { it in minHz..maxHz }
    }

    private fun interpolate(a: Double, b: Double, c: Double): Double {
        val denom = a - 2.0 * b + c
        return if (denom > 1e-9) ((a - c) / (2.0 * denom)).coerceIn(-1.0, 1.0) else 0.0
    }

    private fun staffPeriodError(start: Int, size: Int, lag: Int): Double {
        if (lag !in 1 until size) return Double.POSITIVE_INFINITY
        var diff = 0.0
        var energy = 0.0
        for (j in start until start + size - lag) {
            val a = window[j].toDouble()
            val b = window[j + lag].toDouble()
            val delta = a - b
            diff += delta * delta
            energy += a * a + b * b
        }
        return if (energy > 1e-12) diff / energy else 1.0
    }
}
