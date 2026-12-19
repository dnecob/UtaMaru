package org.example.voicepitchlooper

/** Both tapped divisions are included; the selection never extends the existing score. */
internal class EditorMediaDetectionRange(private val scoreSize: Int, val slots: Int) {
    init { require(slots in listOf(1, 2, 4) && scoreSize in slots..ScoreParser.MAX_BEATS && scoreSize % slots == 0) }
    var firstTap: Int? = null
        private set
    var secondTap: Int? = null
        private set
    val isComplete: Boolean get() = secondTap != null
    fun select(slot: Int) {
        require(slot in 0 until scoreSize)
        val cell = slot / slots * slots
        if (firstTap == null) firstTap = cell else secondTap = cell
    }
    fun highlightedSlots(): IntRange? {
        val a = firstTap ?: return null
        val b = secondTap ?: a
        return minOf(a, b) until maxOf(a, b) + slots
    }
    fun replace(original: List<ScoreNote>, replacement: List<ScoreNote>): List<ScoreNote> {
        require(isComplete && original.size == scoreSize)
        val range = checkNotNull(highlightedSlots())
        require(replacement.size == range.last - range.first + 1)
        return original.toMutableList().apply {
            for ((index, note) in replacement.withIndex()) this[range.first + index] = note
        }
    }
}
