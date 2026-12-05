package org.example.voicepitchlooper

import java.util.Locale
import kotlin.math.max

/** Lightweight user-facing performance monitor. */
internal class AudioPerfMeter {
    companion object {
        private const val PERIOD_NS = 5_000_000_000L
        private const val FRAME_BUDGET_NS = 20_000_000L
    }

    private var periodStart = System.nanoTime()
    private var frames = 0
    private var dspSumNs = 0L
    private var dspMaxNs = 0L
    private var overBudget = 0
    private var overBudgetRun = 0 // A consecutive run may cross a 5-second report boundary.
    private var overBudgetWindowRun = 0
    private var maxOverBudgetRun = 0 // In the current 5-second window.
    private var maxOverBudgetWindowCount = 0 // Highest 5-second overrun count this session.
    private var maxOverBudgetSessionRun = 0 // Longest uninterrupted run this session.
    // These ratios are recorded BEFORE min/max pitch conversion limits are applied.
    // Keep session extrema to make it easy to choose suitable conversion limits.
    private var minRequiredRatio = Double.POSITIVE_INFINITY
    private var maxRequiredRatio = Double.NEGATIVE_INFINITY
    var monitorText: String = "DSP・変換倍率・20ms超過は計測開始から5秒後に表示"
        private set
    var monitorRevision: Int = 0
        private set

    fun recordRequiredRatio(unclampedRatio: Double) {
        if (!unclampedRatio.isFinite() || unclampedRatio <= 0.0) return
        if (unclampedRatio < minRequiredRatio) minRequiredRatio = unclampedRatio
        if (unclampedRatio > maxRequiredRatio) maxRequiredRatio = unclampedRatio
    }

    fun recordRequiredRatios(minimum: Double, maximum: Double) {
        recordRequiredRatio(minimum)
        recordRequiredRatio(maximum)
    }

    fun addFrame(dspNs: Long) {
        frames++
        dspSumNs += dspNs
        dspMaxNs = max(dspMaxNs, dspNs)
        if (dspNs > FRAME_BUDGET_NS) {
            overBudget++
            overBudgetRun++
            overBudgetWindowRun++
            maxOverBudgetRun = max(maxOverBudgetRun, overBudgetWindowRun)
            maxOverBudgetSessionRun = max(maxOverBudgetSessionRun, overBudgetRun)
        } else {
            overBudgetRun = 0
            overBudgetWindowRun = 0
        }

        val now = System.nanoTime()
        if (now - periodStart < PERIOD_NS) return
        val count = frames.coerceAtLeast(1)
        val avgDsp = dspSumNs / count / 1_000_000.0
        val maxDsp = dspMaxNs / 1_000_000.0
        maxOverBudgetWindowCount = max(maxOverBudgetWindowCount, overBudget)
        val minRatioText = if (minRequiredRatio.isFinite())
            String.format(Locale.US, "%.3f", minRequiredRatio) else "—"
        val maxRatioText = if (maxRequiredRatio.isFinite())
            String.format(Locale.US, "%.3f", maxRequiredRatio) else "—"
        monitorText = "最低 / 最大変換倍率（ピッチ変換倍率目安）: ${minRatioText} / ${maxRatioText} 倍\n" +
            "DSP 平均 / 最大 / RTF（直近5秒）: " +
            String.format(Locale.US, "%.2f / %.2f ms / %.2f", avgDsp, maxDsp, avgDsp / 20.0) + "\n" +
            "20ms超過（直近5秒）: ${overBudget}回 / 最大連続 ${maxOverBudgetRun}回\n" +
            "20ms超過（最大記録）: ${maxOverBudgetWindowCount}回/5秒 / 最大連続 ${maxOverBudgetSessionRun}回"
        monitorRevision++
        periodStart = now
        frames = 0
        dspSumNs = 0L; dspMaxNs = 0L
        overBudget = 0; overBudgetWindowRun = 0; maxOverBudgetRun = 0
    }
}
