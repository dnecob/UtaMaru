package org.example.voicepitchlooper

import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.min

/** Only affects live microphone output. Score test tones keep their written rests. */
enum class RestPlaybackMode(val caption: String) {
    HOLD_LAST("直前の音程を維持"),
    SKIP_TO_NEXT("次の音符まで飛ばす"),
    RAW_VOICE("生の声をそのまま出す"),
    SILENCE("無音にする")
}

/** Fill rests in a *temporary playback copy* of the score, never in the saved score.
 * A rest at the start wraps back to the last actual note in the loop.
 */
object RestPlaybackPlan {
    /**
     * Number of beats to jump forward when a rest is encountered, wrapping
     * within the repeated score. Pitched beats return zero; a score containing
     * only rests also returns zero so playback stays silent without looping.
     * Calculated once when playback starts, not on the real-time audio thread.
     */
    fun stepsUntilNextNote(notes: List<ScoreNote>): IntArray {
        require(notes.isNotEmpty())
        val distances = IntArray(notes.size)
        var nextNoteIndex = notes.indexOfFirst { it.frequency != null }
        if (nextNoteIndex < 0) return distances
        for (i in notes.indices.reversed()) {
            if (notes[i].frequency != null) {
                nextNoteIndex = i
            } else {
                distances[i] = (nextNoteIndex - i + notes.size) % notes.size
            }
        }
        return distances
    }

    fun holdLast(notes: List<ScoreNote>): List<ScoreNote> {
        require(notes.isNotEmpty() && notes.any { it.frequency != null })
        var previous = notes.last { it.frequency != null }
        return notes.map { note ->
            if (note.frequency == null) previous
            else { previous = note; note }
        }
    }
}

/** Keeps the original voice delayed by the same ~171 ms as the shifters, to reduce
 * gaps/clicks when moving from shifted voice to bypass and vice versa.
 * A short crossfade prevents abrupt waveform discontinuities at beat boundaries.
 */
class RestOutputMixer(
    private val delaySamples: Int = 8192,
    private val matchImprovedLevel: Boolean = false,
    private val uncappedChordGain: Boolean = false
) {
    enum class Selection { SHIFTED, RAW, SILENCE }

    private val ring = ShortArray(32768)
    // Avoid allocating a 960-sample array every 20ms on the new CEG path.
    // Every slot is overwritten before use; no change in the samples mixed.
    private var delayedFrame = ShortArray(0)
    private val mask = ring.size - 1
    private var written = 0L
    private var shiftedGain = 0.0
    private var rawGain = 0.0
    // Match wet voice loudness to the delayed dry voice during voiced frames only.
    // A conservative gain ceiling avoids amplifying faint artifacts/noise without bound.
    private var levelGain = 1.0
    private var levelGoal = 1.0
    // Only the MIDI path opts into a short, fast recovery after polyphony changes.
    private var chordRecoverySamples = 0

    init { require(delaySamples in 1 until ring.size) }

    fun mix(
        shifted: ShortArray, input: ShortArray, count: Int, selection: Selection,
        voiceDetected: Boolean = false
    ) {
        require(count in 0..shifted.size && count <= input.size)
        mixSamples(input, count, selection, voiceDetected, { shifted[it].toDouble() },
            { shifted[it].toDouble() }) { i, value ->
            shifted[i] = value.roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    internal fun mix(shifted: DoubleArray, input: ShortArray, count: Int, selection: Selection,
                     voiceDetected: Boolean = false, levelReference: DoubleArray? = null,
                     chordCountChanged: Boolean = false) {
        require(count in 0..shifted.size && count <= input.size &&
            (levelReference == null || count <= levelReference.size))
        mixSamples(input, count, selection, voiceDetected, { shifted[it] },
            { levelReference?.get(it) ?: shifted[it] }, chordCountChanged) { i, value -> shifted[i] = value }
    }

    private inline fun mixSamples(input: ShortArray, count: Int, selection: Selection,
                                  voiceDetected: Boolean, read: (Int) -> Double,
                                  readReference: (Int) -> Double, chordCountChanged: Boolean = false,
                                  write: (Int, Double) -> Unit) {
        if (uncappedChordGain && chordCountChanged && selection == Selection.SHIFTED) {
            chordRecoverySamples = 5760 // 120ms at 48kHz, including note attacks.
        } else if (selection != Selection.SHIFTED) {
            chordRecoverySamples = 0
        }
        val fastRecovery = uncappedChordGain && chordRecoverySamples > 0
        chordRecoverySamples = (chordRecoverySamples - count).coerceAtLeast(0)
        val wantShifted = if (selection == Selection.SHIFTED) 1.0 else 0.0
        val wantRaw = if (selection == Selection.RAW) 1.0 else 0.0
        if (delayedFrame.size < count) delayedFrame = ShortArray(count)
        val delayed = delayedFrame
        var wetSquare = 0.0
        var drySquare = 0.0
        var wetPeak = 0.0
        // Construct the actual latency-matched reference before measuring loudness.
        for (i in 0 until count) {
            val index = written.toInt() and mask
            ring[index] = input[i]
            val dry = if (written < delaySamples) 0 else
                ring[(written - delaySamples).toInt() and mask].toInt()
            delayed[i] = dry.toShort()
            if (matchImprovedLevel && voiceDetected && selection == Selection.SHIFTED) {
                val wet = readReference(i)
                wetSquare += wet * wet
                drySquare += dry.toDouble() * dry
                wetPeak = maxOf(wetPeak, kotlin.math.abs(wet))
            }
            written++
        }
        if (matchImprovedLevel && voiceDetected &&
            selection == Selection.SHIFTED && count > 0) {
            val wetRms = sqrt(wetSquare / count)
            val dryRms = sqrt(drySquare / count)
            // Skip quiet/no-pitch frames instead of boosting noise or silent PSOLA gaps.
            if (dryRms > 260.0 && wetRms > 130.0) {
                // Keep the existing safe, conservative normal-PSOLA matcher.
                // CEG is an explicitly uncapped experiment: only Int16 saturation
                // remains, so it can reach the dry voice level even when >4x gain
                // would have been required. No manual OutputBoostProcessor call.
                val desired = if (uncappedChordGain) {
                    (dryRms / wetRms).coerceAtLeast(1.0)
                } else {
                    val peakCeiling = if (wetPeak > 0) 31000.0 / wetPeak else 4.0
                    (dryRms / wetRms).coerceIn(0.75, min(4.0, maxOf(0.75, peakCeiling)))
                }
                // Smooth over multiple 20ms frames: quick enough for a phrase, not pumping per sample.
                // Do not carry a quiet solo note's gain into a louder chord, or
                // the reverse. Leave ordinary phrase tracking unchanged.
                val follow = if (fastRecovery) {
                    if (desired < levelGoal) 1.0 else 0.65
                } else if (desired > levelGoal) 0.18 else 0.12
                levelGoal += (desired - levelGoal) * follow
            }
        }
        val gainFollow = if (fastRecovery) 0.012 else 0.002
        for (i in 0 until count) {
            // Sample-level smoothing avoids a step when the 20ms RMS estimate changes.
            levelGain += (levelGoal - levelGain) * gainFollow
            shiftedGain += (wantShifted - shiftedGain) * 0.004
            rawGain += (wantRaw - rawGain) * 0.004
            val wet = read(i) * (if (matchImprovedLevel) levelGain else 1.0)
            val blended = wet * shiftedGain + delayed[i].toInt() * rawGain
            write(i, blended)
        }
    }
}
