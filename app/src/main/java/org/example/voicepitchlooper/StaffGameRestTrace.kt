package org.example.voicepitchlooper

import kotlin.math.abs
import kotlin.math.floor

/** Half-open interval in score slots, using the same clock as training pitch traces. */
internal data class StaffGameRestSpan(val startSlot: Double, var endSlot: Double)

/** Record only the rest intervals that count as correct in staffGameMatchedSlots.
 * No microphone processing or scoring changes; gaps and voiced intervals are not filled. */
internal fun appendStaffGameRest(
    trace: MutableList<StaffGameRestSpan>, timing: StaffGameTiming,
    from: Double, to: Double, hz: Double?, targetAt: (Int) -> Double?
) {
    val voiced = hz != null && hz.isFinite() && hz > 0.0
    if (voiced) return
    var start = timing.slotAt(from).coerceIn(0.0, timing.slotCount.toDouble())
    val end = timing.slotAt(to).coerceIn(0.0, timing.slotCount.toDouble())
    while (start < end) {
        val slot = floor(start).toInt()
        val stop = minOf(end, slot + 1.0)
        if (targetAt(slot) == null) {
            val last = trace.lastOrNull()
            if (last != null && abs(last.endSlot - start) < 1e-8) {
                last.endSlot = stop
            } else {
                trace.add(StaffGameRestSpan(start, stop))
            }
        }
        start = stop
    }
}

/** First interval whose end is strictly after the left edge of the viewport. */
internal fun firstVisibleStaffGameRest(trace: List<StaffGameRestSpan>, firstSlot: Double): Int {
    var lo = 0
    var hi = trace.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (trace[mid].endSlot <= firstSlot) lo = mid + 1 else hi = mid
    }
    return lo
}
