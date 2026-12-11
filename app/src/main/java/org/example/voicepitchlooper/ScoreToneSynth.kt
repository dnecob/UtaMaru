package org.example.voicepitchlooper

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Exact-beat clock for the score test tone (48kHz audio samples, not UI timers).
 * Non-integer samples/beat are distributed deterministically, without drift.
 * Used both by the main test-player and the full-screen score editor.
 */
class ScoreToneSynth(
    notes: List<ScoreNote>,
    private val bpm: Double,
    private val sampleRate: Int = 48_000,
    initialBeat: Int = 0
) {
    private val score = notes.toList()
    private val bpmUnits = scoreBpmUnits(bpm)
    private val beatDenominator = sampleRate * 60L * SCORE_BPM_SCALE / ScoreParser.SLOTS_PER_QUARTER
    private val weights = DoubleArray(10)
    private val runStart = IntArray(score.size)
    private val runEnd = IntArray(score.size)
    private val startSlot = initialBeat
    private var weightSum = 1.0
    private var previousBeat = -1
    private var samplePosition = 0L
    private var phase = 0.0
    private val fadeFraction = 0.006 * bpm * ScoreParser.SLOTS_PER_QUARTER / 60.0

    init {
        require(score.isNotEmpty())
        require(bpm in ScoreParser.MIN_BPM.toDouble()..ScoreParser.MAX_BPM.toDouble() && sampleRate > 0)
        require(initialBeat in score.indices)
        // Seek to the first sample belonging to the requested beat. Using the
        // same integer beat clock keeps timing aligned after seeking and looping.
        samplePosition = (initialBeat.toLong() * beatDenominator + bpmUnits - 1) / bpmUnits
        for (i in score.indices) runStart[i] = if (i > 0 && score[i].frequency == score[i - 1].frequency) runStart[i - 1] else i
        for (i in score.indices.reversed()) runEnd[i] = if (i < score.lastIndex && score[i].frequency == score[i + 1].frequency) runEnd[i + 1] else i + 1
    }

    val sampleCount: Long get() = samplePosition
    val currentBeat: Int get() = beatAt(samplePosition)
    // Fractional slot for the UI only; the sample clock and render path are unchanged.
    val currentPosition: Double get() = positionAtSample(samplePosition)

    fun positionAtSample(sample: Long): Double {
        val cycle = beatDenominator * score.size
        return ((sample * bpmUnits) % cycle).toDouble() / beatDenominator
    }

    fun beatAt(sample: Long): Int =
        (((sample.coerceAtLeast(0L) * bpmUnits) / beatDenominator) % score.size).toInt()

    /** Writes exactly [count] samples, including accurate boundaries *inside* the block. */
    fun render(out: ShortArray, count: Int = out.size) {
        require(count in 0..out.size)
        for (i in 0 until count) {
            val beat = beatAt(samplePosition)
            val hz = score[beat].frequency
            if (beat != previousBeat) {
                previousBeat = beat
                if (hz != null) {
                    weightSum = 0.0
                    for (h in weights.indices) {
                        val partial = hz * (h + 1)
                        val bass = partial * partial / (partial * partial + 190.0 * 190.0)
                        val treble = 1.0 / (1.0 + (partial / 2300.0).pow(4.0))
                        val weight = bass * treble / (h + 1).toDouble().pow(0.72)
                        weights[h] = weight
                        weightSum += weight
                    }
                }
            }
            if (hz == null) {
                out[i] = 0
            } else {
                val beatPart = (samplePosition * bpmUnits % beatDenominator).toDouble() /
                    beatDenominator.toDouble()
                // Short predictable fades prevent clicks while preserving the actual beat length.
                val firstCycle = samplePosition * bpmUnits / beatDenominator < score.size
                val start = if (firstCycle) maxOf(startSlot, runStart[beat]) else runStart[beat]
                val envelope = min(1.0, min((beat - start + beatPart) / fadeFraction,
                    (runEnd[beat] - beat - beatPart) / fadeFraction)).coerceAtLeast(0.0)
                phase += 2.0 * PI * hz / sampleRate
                if (phase >= 2.0 * PI) phase -= 2.0 * PI
                var wave = 0.0
                for (h in weights.indices) wave += sin(phase * (h + 1)) * weights[h]
                out[i] = (wave / weightSum.coerceAtLeast(1.0e-8) * 27000.0 * envelope)
                    .toInt().coerceIn(-32768, 32767).toShort()
            }
            samplePosition++
        }
    }
}
