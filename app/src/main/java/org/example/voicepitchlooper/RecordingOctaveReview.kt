package org.example.voicepitchlooper

/** Conservative post-recording review. Keeps raw decisions independent of
 * corrections, so an erroneous correction cannot propagate along the score.
 * No PCM is retained and no adjacent cell's audio is included in detection.
 */
internal class RecordingOctaveReview {
    private data class Cell(val index: Int, val hz: Double?, val note: Int?, val alternate: Int?)
    private var before: Cell? = null
    private var previous: Cell? = null
    private val corrections = ArrayList<Pair<Int, Int>>()

    val previousHz: Double? get() = previous?.takeIf { it.note != null }?.hz

    fun add(index: Int, hz: Double?, note: Int?, alternate: Int?) {
        val left = before
        val middle = previous
        // Only correct a fully recorded single-cell excursion flanked by
        // the same real note. Never bridge a rest, a gap or the take edges.
        val target = left?.note
        if (left != null && middle != null && target != null && note == target &&
            left.index + 1 == middle.index && middle.index + 1 == index &&
            middle.note != null && middle.alternate == target &&
            (kotlin.math.abs(middle.note - target) == 12 || kotlin.math.abs(middle.note - target) == 24)) {
            corrections.add(middle.index to target)
        }
        before = previous
        previous = Cell(index, hz, note, alternate)
    }

    fun applyCorrections(onBeat: (Int, Int?) -> Unit) {
        for ((index, note) in corrections) onBeat(index, note)
        corrections.clear()
    }
}
