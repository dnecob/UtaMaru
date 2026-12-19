package org.example.voicepitchlooper

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.cos
import kotlin.math.PI

/** Extend the vowel before its decay for confirmed short quiet gaps in the existing 48kHz PSOLA source ring.
 * Does not alter microphone PCM, pitch detection, score clock or noise gate. */
internal class ShortGapLegato(private val ring: FloatArray) {
    private val mask = ring.size - 1
    // At 48kHz: extend up to 100ms, leaving 10ms for the consonant.
    private val maxFillSamples = 4800
    private val consonantMarginSamples = 480
    private val maxGapSamples = maxFillSamples + consonantMarginSamples
    private var gap = -1L
    private val seed = DoubleArray(4 * 686)
    private val loopWave = DoubleArray(3 * 686)
    private val statTime = LongArray(64) { Long.MIN_VALUE }
    private val statSum = DoubleArray(64)
    private val statSq = DoubleArray(64)
    private val fadeTable = DoubleArray(1025) { 0.5 - 0.5 * cos(PI * it / 1024.0) }
    private fun statSlot(t: Long) = ((t / 240).toInt() and 63)
    private var inspectedUntil = -1L
    private var vowelRms = 0.0
    private var lastEnd = -1L
    private var lastHz = 0.0
    private var lastRms = 0.0
    private var enabledFrom = -1L
    private fun at(t: Long) = ring[t.toInt() and mask].toDouble()
    private fun quietThreshold(rms: Double) = (rms * 0.22).coerceIn(0.0025, 0.006)

    fun inspect(start: Long, length: Int, hz: Double?, futureRms: Double,
                latestRead: Long, voicedHistory: ByteArray, enabled: Boolean,
                onRepair: ((Long, Long) -> Unit)? = null) {
        if (!enabled || length % 240 != 0 || (inspectedUntil >= 0L && start != inspectedUntil)) {
            gap = -1L; lastEnd = -1L; enabledFrom = -1L; inspectedUntil = -1L
            if (!enabled || length % 240 != 0) return
        }
        inspectedUntil = start + length
        if (enabledFrom < 0L) enabledFrom = start
        var p = start
        while (p < start + length) {
            var sum = 0.0; var squares = 0.0; var peak = 0.0
            for (i in 0 until 240) {
                val x = at(p + i)
                sum += x; squares += x * x; peak = maxOf(peak, abs(x))
            }
            val slot = statSlot(p)
            statTime[slot] = p; statSum[slot] = sum; statSq[slot] = squares
            val rms = sqrt((squares / 240 - (sum / 240) * (sum / 240)).coerceAtLeast(0.0))
            if (gap >= 0L) {
                val quiet = rms < quietThreshold(vowelRms) && peak < maxOf(0.012, vowelRms * 0.8)
                if (!quiet) {
                    val duration = (p - gap).toInt()
                    val resumes = maxOf(rms, futureRms) >= maxOf(0.008, vowelRms * 0.40)
                    // Retain 10ms before the next detected consonant; extend at most 100ms.
                    val fill = minOf(maxFillSamples, duration - consonantMarginSamples)
                    if (duration <= maxGapSamples && fill >= 480 && resumes)
                        repair(gap, fill, latestRead, voicedHistory, onRepair)
                    gap = -1L; lastEnd = -1L
                } else if (p + 240 - gap > maxGapSamples) {
                    gap = -1L; lastEnd = -1L
                }
            } else if (lastEnd >= 0L && p - lastEnd <= 960 &&
                rms < quietThreshold(lastRms) && peak < maxOf(0.012, lastRms * 0.8)) {
                gap = p; vowelRms = lastRms
                lastEnd = -1L
            } else if (rms >= 0.008 && hz != null && hz.isFinite() && hz in 70.0..1000.0) {
                lastEnd = p + 240; lastHz = hz; lastRms = rms
            }
            p += 240
        }
    }

    private fun findPeriod(end: Long, hz: Double): Int {
        val nominal = (48000.0 / hz).roundToInt()
        val low = (nominal * 0.82).roundToInt().coerceAtLeast(48)
        val high = (nominal * 1.18).roundToInt().coerceAtMost(686)
        val window = maxOf(480, nominal * 2)
        if (end - window - high < enabledFrom || low > high) return 0
        val base = end.toInt() - 1
        var aa = 0.0
        var i = 0
        while (i < window) {
            val a = ring[(base - i) and mask].toDouble()
            aa += a * a; i += 4
        }
        if (aa < 1e-5) return 0
        var best = 0.0; var lagBest = 0
        val step = if (nominal < 120) 4 else 8
        var lag = low
        while (lag <= high) {
            val corr = correlation(base, window, lag, aa)
            if (corr > best) { best = corr; lagBest = lag }
            lag += step
        }
        if (lagBest == 0) return 0
        val lo = maxOf(low, lagBest - step)
        val hi = minOf(high, lagBest + step)
        for (fine in lo..hi step 2) {
            val corr = correlation(base, window, fine, aa)
            if (corr > best) { best = corr; lagBest = fine }
        }
        return if (best >= 0.75) lagBest else 0
    }

    private fun correlation(base: Int, window: Int, lag: Int, aa: Double): Double {
        var bb = 0.0; var ab = 0.0; var i = 0
        while (i < window) {
            val a = ring[(base - i) and mask].toDouble()
            val b = ring[(base - i - lag) and mask].toDouble()
            bb += b * b; ab += a * b; i += 4
        }
        return if (bb < 1e-5) 0.0 else ab / sqrt(aa * bb)
    }

    private fun cachedRms10(end: Long): Double {
        val a = statSlot(end - 480); val b = statSlot(end - 240)
        if (statTime[a] != end - 480 || statTime[b] != end - 240) return 0.0
        val mean = (statSum[a] + statSum[b]) / 480
        return sqrt(((statSq[a] + statSq[b]) / 480 - mean * mean).coerceAtLeast(0.0))
    }

    private fun rmsAt(end: Long, count: Int): Double {
        var sum = 0.0; var sq = 0.0
        for (i in 0 until count) { val x = at(end - count + i); sum += x; sq += x*x }
        return sqrt((sq/count - (sum/count)*(sum/count)).coerceAtLeast(0.0))
    }

    private fun smooth(n: Int, d: Int): Double = fadeTable[if (n >= d) 1024 else if (n <= 0) 0 else n * 1024 / d]

    private fun repair(quietStart: Long, fill: Int, latestRead: Long, voicedHistory: ByteArray,
                       onRepair: ((Long, Long) -> Unit)?) {
        // Up to 80ms back, but never rewrite already-read source history.
        val desiredEarliest = maxOf(quietStart - 3840, enabledFrom + 480)
        val earliest = maxOf(desiredEarliest, latestRead + 1)
        val latest = quietStart - 480
        if (earliest > latest) {
            return
        }
        var peakRms = 0.0
        var t = latest
        while (t >= earliest) { peakRms = maxOf(peakRms, cachedRms10(t)); t -= 240 }
        if (peakRms < 0.008) return
        var anchor = latest
        var period = 0
        var attempts = 0
        // Prefer the last strong, slowly changing vowel. Bound correlation work.
        while (anchor >= earliest && attempts < 2) {
            val level = cachedRms10(anchor)
            if (level >= peakRms * 0.85 && cachedRms10(anchor + 240) >= level * 0.85) {
                attempts++
                val candidate = findPeriod(anchor, lastHz)
                if (candidate > 0 && anchor - 4L * candidate >= enabledFrom) {
                    period = candidate; break
                }
            }
            anchor -= 240
        }
        if (period == 0) return
        // Retain four real cycles; loop three with a one-cycle phase overlap.
        val seedStart = anchor - 4L * period
        val reference = rmsAt(anchor, period)
        if (reference < 0.006) return
        for (c in 0 until 4) {
            val level = rmsAt(seedStart + (c + 1L) * period, period)
            if (level < reference * 0.45 || level > reference * 2.2) return
            val gain = (reference / level).coerceIn(0.75, 1.33)
            for (j in 0 until period) seed[c*period+j] = at(seedStart + c*period+j) * gain
        }
        val total = (quietStart + fill - anchor).toInt()
        val fadeIn = 480
        // Start the release within the sustained vowel when needed, not just in
        // the quiet gap. Keep the end position and leave room for the onset blend.
        val fadeOut = minOf(1440, (total - fadeIn).coerceAtLeast(1))
        val loopLength = 3 * period
        for (phase in 0 until loopLength) {
            loopWave[phase] = if (phase < period) {
                val w = smooth(phase, period)
                seed[3 * period + phase] * (1.0 - w) + seed[phase] * w
            } else seed[phase]
        }
        var phase = 0
        for (i in 0 until total) {
            val wave = loopWave[phase]
            if (++phase == loopLength) phase = 0
            val inMix = smooth(i, fadeIn)
            val release = smooth(total - 1 - i, fadeOut)
            // Stay louder through the first part of the release, while retaining
            // zero slope at both endpoints. No additional trig or search work.
            val tail = release + 0.5 * release * (1.0 - release)
            val idx = (anchor + i).toInt() and mask
            val mix = inMix * tail
            ring[idx] = (ring[idx] * (1.0 - mix) + wave * mix).toFloat()
            if (mix > 0.0) voicedHistory[idx] = 1
        }
        // Only report the genuinely extended quiet interval, not the original
        // vowel or the reserved 10ms consonant margin. PCM is unchanged.
        onRepair?.invoke(quietStart, quietStart + fill - 1L)
    }
}
