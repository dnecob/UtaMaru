package org.example.voicepitchlooper

import java.util.Locale
import kotlin.math.roundToLong

/** Time range arithmetic shared by the slider, buttons and automatic boundary actions. */
internal object MidiTimeRange {
    const val STEP = 2400L // 100 ms at the MIDI plan's 24 kHz rate
    const val HOLD_MS = 1000L
    const val REPEAT_MS = 100L
    fun minGap(total: Long) = minOf(24L, total)
    fun initial(loop: MidiLoop?, total: Long): MidiLoop {
        require(total > 0)
        if (loop != null && loop.a >= 0 && loop.b > loop.a && loop.b <= total) return loop
        val a = (loop?.a ?: 0L).coerceIn(0L, total - minGap(total))
        val b = (loop?.b ?: total).coerceIn(a + minGap(total), total)
        return MidiLoop(a, b)
    }
    fun snap(fraction: Double, total: Long): Long {
        if (fraction <= 0) return 0L
        if (fraction >= 1) return total
        return ((fraction * total / STEP).roundToLong() * STEP).coerceIn(0L, total)
    }
    fun step(loop: MidiLoop, total: Long, isA: Boolean, direction: Int): MidiLoop {
        require(direction == -1 || direction == 1)
        val gap = minOf(minGap(total), loop.b - loop.a)
        return if (isA) loop.copy(a = (loop.a + direction * STEP).coerceIn(0L, loop.b - gap))
        else loop.copy(b = (loop.b + direction * STEP).coerceIn(loop.a + gap, total))
    }
    fun autoStart(loop: MidiLoop, notes: MidiLoop): MidiLoop =
        MidiLoop(notes.a, if (loop.b > notes.a) loop.b else notes.b)
    fun autoEnd(loop: MidiLoop, notes: MidiLoop): MidiLoop =
        MidiLoop(if (loop.a < notes.b) loop.a else notes.a, notes.b)
    fun format(samples: Long): String {
        val ms = (samples + 12) / 24
        val minutes = ms / 60000
        val seconds = ms / 1000 % 60
        val millis = ms % 1000
        // Auto boundaries need not be on a tenth of a second. Show that precision
        // rather than suggesting the selected note boundary was rounded to 100 ms.
        return if (millis % 100 == 0L) String.format(Locale.ROOT, "%d:%02d.%d", minutes, seconds, millis / 100)
        else String.format(Locale.ROOT, "%d:%02d.%03d", minutes, seconds, millis)
    }
}

/** Maps the rendered MIDI's millisecond clock back to the original song position.
 * Segment boundaries use the same cumulative rounding as the preview SMF writer. */
internal class MidiPreviewTimeline(val ranges: List<Pair<Long, Long>>) {
    private val endsMs = LongArray(ranges.size)
    init {
        require(ranges.isNotEmpty() && ranges.all { (a, b) -> a >= 0 && b > a })
        var base = 0L
        ranges.forEachIndexed { index, (a, b) ->
            base += b - a
            endsMs[index] = (base + 12) / 24
        }
    }
    val durationMs: Long get() = endsMs.last()

    /** True until the one B-to-A seam has actually been reached. */
    fun hasWrapRemaining(elapsedMs: Long): Boolean = ranges.size > 1 && elapsedMs < endsMs.first()

    fun sourcePosition(elapsedMs: Long): Long {
        val elapsed = elapsedMs.coerceIn(0L, durationMs)
        var startMs = 0L
        ranges.forEachIndexed { index, (a, b) ->
            val endMs = endsMs[index]
            if (elapsed < endMs) return (a + (elapsed - startMs) * 24L).coerceIn(a, b)
            startMs = endMs
        }
        return ranges.last().second
    }
}
