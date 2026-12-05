package org.example.voicepitchlooper

import java.util.Locale
import kotlin.math.max

/** Per-frame thread CPU accounting; no allocations or formatting in add(). */
internal class DspCpuTimes {
    private var valid = 0
    private var cpuSum = 0L
    private var cpuMax = 0L
    private var offSum = 0L
    private var offMax = 0L
    private var cpuOver = 0
    private var wallOnlyOver = 0
    private var clockMismatch = 0

    fun add(wallNs: Long, cpuNs: Long) {
        if (wallNs < 0 || cpuNs < 0) return
        valid++
        if (cpuNs > wallNs) clockMismatch++
        val off = max(0L, wallNs - cpuNs)
        cpuSum += cpuNs
        cpuMax = max(cpuMax, cpuNs)
        offSum += off
        offMax = max(offMax, off)
        if (cpuNs > 20_000_000L) cpuOver++
        if (wallNs > 20_000_000L && cpuNs <= 20_000_000L) wallOnlyOver++
    }

    fun summary(frames: Int): String {
        if (valid == 0) return "DSP_CPU unavailable (valid=0/$frames)"
        val cpuAvg = cpuSum.toDouble() / valid / 1e6
        return String.format(Locale.US,
            "DSP_CPU avg=%.3fms max=%.3fms RTF_CPU=%.3f | OFF_CPU_EST avg=%.3fms max=%.3fms | CPU_over20=%d wall_only_over20=%d valid=%d/%d clock_mismatch=%d",
            cpuAvg, cpuMax / 1e6, cpuAvg / 20.0, offSum.toDouble() / valid / 1e6,
            offMax / 1e6, cpuOver, wallOnlyOver, valid, frames, clockMismatch)
    }

    fun reset() {
        valid = 0; cpuSum = 0; cpuMax = 0; offSum = 0; offMax = 0
        cpuOver = 0; wallOnlyOver = 0; clockMismatch = 0
    }
}
