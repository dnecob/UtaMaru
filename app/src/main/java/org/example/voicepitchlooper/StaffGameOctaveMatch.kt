package org.example.voicepitchlooper

import kotlin.math.*

/** Runs on the capture thread, after attack filtering. Keep both hops because
 * the attack filter can emit the preceding hop during the next callback. */
internal class StaffGameOctaveMatch(
    private val timing: StaffGameTiming,
    private val targets: DoubleArray,
    private val emit: (Double, Double, Double?) -> Unit
) {
    private val pcm = ShortArray(3840)
    private val weighted = DoubleArray(1920)
    private val cosine = DoubleArray(1920)
    private val sine = DoubleArray(1920)
    private val hann = DoubleArray(1920) { 0.5 - 0.5 * cos(2 * PI * it / 1919) }

    // allowAttack and accept may inspect exactly the same PCM and candidate.
    private var cachedFrom = Double.NaN
    private var cachedTo = 0.0
    private var cachedRaw = 0.0
    private var cachedHz = 0.0
    private var cachedResult = false

    fun singleTarget(from: Double, to: Double): Double {
        val slot = floor(timing.slotAt(from) + 1e-9).toInt()
        if (timing.slotAt(to) > slot + 1.0 + 1e-9) return 0.0
        return targets.getOrNull(slot) ?: 0.0
    }

    fun write(input: ShortArray, offset: Int, length: Int, sample: Long) {
        cachedFrom = Double.NaN
        val index = (sample % pcm.size).toInt()
        val first = minOf(length, pcm.size - index)
        input.copyInto(pcm, index, offset, offset + first)
        if (first < length) input.copyInto(pcm, 0, offset + first, offset + length)
    }

    // For a new, unconfirmed attack, retain the normal hold when an
    // octave shift would require spectral evidence we do not have.
    fun allowAttack(from: Double, to: Double, hz: Double): Boolean {
        val first = floor(timing.slotAt(from) + 1e-9).toInt()
        val last = ceil(timing.slotAt(to) - 1e-9).toInt() - 1
        for (i in first..last) {
            val target = targets.getOrNull(i) ?: return false
            if (target <= 0.0) return false
            val shifted = candidate(hz, target)
            if (shifted != hz && !supported(from, to, hz, shifted)) return false
        }
        return true
    }

    fun accept(from: Double, to: Double, hz: Double?) {
        if (hz == null || hz <= 0 || !hz.isFinite()) return emit(from, to, hz)
        var start = from
        var slot = floor(timing.slotAt(from) + 1e-9).toInt().coerceAtLeast(0)
        while (start < to) {
            val boundary = timing.leadSeconds + (slot + 1) * timing.slotSeconds
            val end = if (boundary >= to - 1e-9) to else boundary
            if (end <= start) break
            val target = targets.getOrNull(slot) ?: 0.0
            val candidate = candidate(hz, target)
            val value = if (candidate != hz && supported(from, to, hz, candidate)) candidate else hz
            emit(start, end, value)
            start = end
            slot++
        }
    }

    private fun candidate(hz: Double, target: Double): Double {
        if (target <= 0 || !target.isFinite()) return hz
        val distance = 12 * log2(target / hz)
        if (abs(distance) + 1e-9 < 10.0) return hz
        val shifted = Math.scalb(hz, (distance / 12).roundToInt())
        return if (shifted in 30.0..2100.0) shifted else hz
    }

    // Test the shifted measured frequency, never snap to the score.
    private fun supported(from: Double, to: Double, raw: Double, f: Double): Boolean {
        if (from == cachedFrom && to == cachedTo && raw == cachedRaw && f == cachedHz) return cachedResult
        cachedFrom = from
        cachedTo = to
        cachedRaw = raw
        cachedHz = f
        cachedResult = measure(from, to, raw, f)
        return cachedResult
    }

    private fun measure(from: Double, to: Double, raw: Double, f: Double): Boolean {
        val first = (from * 48000).roundToLong()
        val n = ((to * 48000).roundToLong() - first).toInt()
        if (n !in 960..1920 || f * n < 2.5 * 48000) return false
        // Remove the measured sinusoid so a strong nearby fundamental
        // cannot mask a weak octave component in the short window.
        val step = 2 * PI * raw / 48000
        val dc = cos(step)
        val ds = sin(step)
        var c = 1.0
        var s = 0.0
        var cc = 0.0
        var cs = 0.0
        var ss = 0.0
        var xc = 0.0
        var xs = 0.0
        var energy = 0.0
        var index = (first % pcm.size).toInt()
        for (i in 0 until n) {
            val w = if (n == 1920) hann[i] else 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
            val x = pcm[index].toDouble()
            if (++index == pcm.size) index = 0
            weighted[i] = x * w
            energy += x * x * w
            cosine[i] = c * w
            sine[i] = s * w
            cc += cosine[i] * c
            ss += sine[i] * s
            cs += cosine[i] * s
            xc += cosine[i] * x
            xs += sine[i] * x
            val next = c * dc - s * ds
            s = c * ds + s * dc
            c = next
        }
        val det = cc * ss - cs * cs
        if (det <= 1e-9) return false
        val a = (xc * ss - xs * cs) / det
        val b = (xs * cc - xc * cs) / det
        for (i in 0 until n) weighted[i] -= a * cosine[i] + b * sine[i]
        val peak = power(f, n)
        val bin = 48000.0 / n
        if (peak <= energy * n * 0.00025) return false
        val side = max(power(f - bin, n), power(f + bin, n))
        if (peak < 1.45 * side) return false
        return peak > 5 * max(power(f - 2 * bin, n), power(f + 2 * bin, n))
    }

    private fun power(f: Double, n: Int): Double {
        val k = 2 * cos(2 * PI * f / 48000)
        var a = 0.0
        var b = 0.0
        for (i in 0 until n) {
            val v = weighted[i] + k * a - b
            b = a
            a = v
        }
        return a * a + b * b - k * a * b
    }
}
