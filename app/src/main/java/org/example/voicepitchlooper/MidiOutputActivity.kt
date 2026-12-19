package org.example.voicepitchlooper

/** Input activity + successful legato repairs, on the same sample clock as PSOLA.
 * This does not change voice gate gain or infer activity from drum audio. */
internal class MidiOutputActivity(private val delay: Int, private val frame: Int,
                                  private val firstEligibleSample: Long) {
    init { require(delay >= frame && frame > 0 && firstEligibleSample >= 0) }
    private val history = ByteArray(delay + frame + 1)
    private val active = BooleanArray(frame)
    private val runEnds = IntArray(frame)
    private var written = 0L
    private var pending = 0
    var advancedSamples = 0
        private set
    private fun index(position: Long) = (position % history.size).toInt()

    fun write(strongVoice: Boolean, length: Int) {
        check(pending == 0 && length in 1..frame)
        for (i in 0 until length) {
            val t = written + i
            history[index(t)] = if (strongVoice && t >= firstEligibleSample) 1 else 0
        }
        written += length
        pending = length
    }

    // Called only after the source ring has actually been repaired. Never
    // reactivate already emitted samples, startup grace, or the consonant margin.
    val repairListener: (Long, Long) -> Unit = { start, end ->
        val first = maxOf(start, firstEligibleSample, written - pending - delay, 0L)
        val last = minOf(end, written)
        var t = first
        while (t < last) { history[index(t)] = 1; t++ }
    }

    fun read(length: Int) {
        check(pending == length)
        advancedSamples = 0
        val start = written - length - delay
        for (i in 0 until length) {
            val t = start + i
            val yes = t >= 0 && history[index(t)].toInt() != 0
            active[i] = yes
            if (yes) advancedSamples++
        }
        var end = length
        for (i in length - 1 downTo 0) {
            if (i == length - 1 || active[i] != active[i + 1]) end = i + 1
            runEnds[i] = end
        }
        pending = 0
    }

    fun advancesAt(offset: Int): Boolean = active[offset]
    fun runLengthAt(offset: Int): Int = runEnds[offset] - offset
}
