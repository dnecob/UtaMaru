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
        require(downsampleFactor == 2 || downsampleFactor == 4)
        require(minHz in 30.0..70.0 && maxHz in 1000.0..2100.0)
        require(analysisRate == 12_000.0 || analysisRate == 24_000.0)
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
    private var gamePendingHz: Double? = null
    private var gamePendingFrames = 0

    fun detect(): Double? {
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
            val hz = detectStaffPitch()
            return if (gameOctaveGuard) guardGameOctave(hz) else hz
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
    private fun resetGameOctaveGuard() {
        gamePreviousHz = null
        gameStableFrames = 0
        gamePendingHz = null
        gamePendingFrames = 0
    }

    // Only for continuous game capture, never for beat-quantized recording.
    // A previous pitch is not a target note: it is usable only when the
    // current waveform still supports the corresponding octave.
    private fun guardGameOctave(raw: Double?): Double? {
        if (raw == null) { resetGameOctaveGuard(); return null }
        val prior = gamePreviousHz
        if (prior != null && gameStableFrames >= 2) {
            val distance = 12.0 * kotlin.math.log2(raw / prior)
            val octaves = kotlin.math.round(distance / 12.0).toInt()
            if (kotlin.math.abs(octaves) in 1..2 && kotlin.math.abs(distance - 12.0 * octaves) <= 1.0) {
                val alternate = raw / Math.pow(2.0, octaves.toDouble())
                if (alternate in minHz..maxHz) {
                    val rawError = staffFrequencyError(0, windowSize, raw)
                    val alternateError = staffFrequencyError(0, windowSize, alternate)
                    // A clean higher pitch with indistinguishable periods is
                    // not evidence of the old lower fundamental. Likewise a
                    // new lower pitch with a clearly worse short period wins.
                    val ambiguous = if (octaves > 0) {
                        alternateError <= 0.36 && alternateError <= rawError + 0.035 &&
                            (rawError > 0.10 || rawError - alternateError > 0.025)
                    } else {
                        alternateError <= 0.33 && alternateError <= rawError + 0.065
                    }
                    if (ambiguous) {
                        val pending = gamePendingHz
                        gamePendingFrames = if (pending != null &&
                            kotlin.math.abs(12.0 * kotlin.math.log2(raw / pending)) <= 1.0) gamePendingFrames + 1 else 1
                        gamePendingHz = raw
                        // At 40ms updates, defer at most two ambiguous frames.
                        if (gamePendingFrames <= 2) {
                            gamePreviousHz = alternate
                            return alternate
                        }
                    }
                }
            }
        }
        gamePendingHz = null
        gamePendingFrames = 0
        gameStableFrames = if (prior != null && kotlin.math.abs(12.0 * kotlin.math.log2(raw / prior)) <= 1.0)
            minOf(2, gameStableFrames + 1) else 1
        gamePreviousHz = raw
        return raw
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
            for (j in start until start + length) {
                val delta = (window[j] - window[j + lag]).toDouble()
                difference += delta * delta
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
