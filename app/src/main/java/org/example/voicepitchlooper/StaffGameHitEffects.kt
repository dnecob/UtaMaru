package org.example.voicepitchlooper

/** UI-thread-only feedback. Uses the already judged trace, never re-scores audio. */
internal class StaffGameHitEffects {
    companion object {
        const val WAVE_LIFE_MS = 330L
        const val WAVE_DELAY_MS = 90L
        const val LIFE_MS = WAVE_LIFE_MS + WAVE_DELAY_MS
        const val REPEAT_MS = 250L
        const val MAX_BURSTS = 4
    }

    class Burst {
        var startedMs = -1L
        var hz = 0.0
        var alternate = false
    }

    // Fixed storage: no per-hit or per-animation-frame particle allocations.
    val bursts = Array(MAX_BURSTS) { Burst() }
    private var next = 0
    private var wasMatching = false
    private var lastEmissionMs = -1L
    private var alternate = false

    fun clear() {
        for (burst in bursts) burst.startedMs = -1L
        next = 0
        wasMatching = false
        lastEmissionMs = -1L
        alternate = false
    }

    fun onPitch(timing: StaffGameTiming, from: Double, to: Double, hz: Double?,
                last: StaffGamePitchSpan?, nowMs: Long) {
        val start = timing.slotAt(from).coerceIn(0.0, timing.slotCount.toDouble())
        val end = timing.slotAt(to).coerceIn(0.0, timing.slotCount.toDouble())
        // A silent sample leaves the old trace intact. Require a voiced, nonempty
        // interval ending at the latest trace span, so old hits cannot fire again.
        val matching = hz != null && hz.isFinite() && hz > 0.0 && start < end &&
            last != null && last.matchesTarget && last.hz == hz && last.endSlot == end
        if (matching && (!wasMatching || nowMs - lastEmissionMs >= REPEAT_MS)) {
            val burst = bursts[next]
            burst.startedMs = nowMs
            burst.hz = hz!!
            burst.alternate = alternate
            alternate = !alternate
            next = (next + 1) % MAX_BURSTS
            lastEmissionMs = nowMs
        }
        wasMatching = matching
    }
}
