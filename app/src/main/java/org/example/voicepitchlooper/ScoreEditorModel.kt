package org.example.voicepitchlooper

/** Editable score model. Each cell represents exactly one sixteenth note. */
class ScoreEditorModel(source: List<ScoreNote>) {
    private val items = source.toMutableList()

    init {
        require(items.isNotEmpty() && items.size <= ScoreParser.MAX_BEATS)
        // Pad partial bars to 16 slots.
        // All later measure operations assume the model has complete 4/4 bars.
        while (items.size % ScoreParser.SLOTS_PER_BAR != 0) items.add(ScoreNote("休符", null))
    }

    companion object {
        /** Returns diatonic position, alteration and octave for staff rendering. */
        fun pitchParts(label: String): Triple<Int, Int, Int>? {
            val m = Regex("^([A-G])([#b]?)([1-6])$").matchEntire(label) ?: return null
            val diatonic = when (m.groupValues[1]) {
                "C" -> 0; "D" -> 1; "E" -> 2; "F" -> 3;
                "G" -> 4; "A" -> 5; else -> 6
            }
            val alteration = when (m.groupValues[2]) { "#" -> 1; "b" -> -1; else -> 0 }
            return Triple(diatonic, alteration, m.groupValues[3].toInt())
        }
    }

    val size: Int get() = items.size
    fun noteAt(step: Int): ScoreNote = items[step]
    fun notes(): List<ScoreNote> = items.toList()

    /** Natural notes and sharps; flats from a text score are retained until edited. */
    fun setPitch(step: Int, semitoneInOctave: Int, octave: Int, count: Int = 1) {
        require(step in items.indices && semitoneInOctave in 0..11 && octave in 1..6)
        val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        require(count in listOf(1, 2, 4) && step % count == 0 && step + count <= items.size)
        val note = ScoreParser.parse(names[semitoneInOctave] + octave).single()
        repeat(count) { items[step + it] = note }
    }

    fun setRest(step: Int, count: Int = 1) {
        require(count in listOf(1, 2, 4) && step >= 0 && step % count == 0 && step + count <= items.size)
        repeat(count) { items[step + it] = ScoreNote("休符", null) }
    }

    /** Pad to a chosen number of beats without truncating an existing score. */
    fun ensureAtLeastBeats(beats: Int) {
        require(beats in 1..ScoreParser.MAX_BEATS && beats % ScoreParser.SLOTS_PER_BAR == 0)
        while (items.size < beats) items.add(ScoreNote("休符", null))
    }

    fun appendRests(count: Int) {
        require(count > 0 && count % ScoreParser.SLOTS_PER_BAR == 0)
        check(items.size + count <= ScoreParser.MAX_BEATS) { "音符は最大16384個（1024小節）までです" }
        repeat(count) { items.add(ScoreNote("休符", null)) }
    }

    /** Whole-measure insertion keeps 4/4 measure boundaries aligned. */
    fun insertRests(index: Int, count: Int) {
        require(count > 0 && count % ScoreParser.SLOTS_PER_BAR == 0 && index in 0..items.size && index % ScoreParser.SLOTS_PER_BAR == 0)
        check(items.size + count <= ScoreParser.MAX_BEATS) { "音符は最大16384個（1024小節）までです" }
        repeat(count) { items.add(index, ScoreNote("休符", null)) }
    }

    /** Delete the selected four-beat bar and shift later bars left. Keep at least one bar. */
    fun removeSelectedMeasure(selectedBeat: Int) {
        require(selectedBeat in items.indices)
        check(items.size > ScoreParser.SLOTS_PER_BAR) { "1小節（4拍）より短くできません" }
        val from = (selectedBeat / 16) * 16
        items.subList(from, from + 16).clear()
    }

    fun selectedMeasureHasNotes(selectedBeat: Int): Boolean {
        require(selectedBeat in items.indices)
        val from = (selectedBeat / 16) * 16
        return items.subList(from, from + 16).any { it.frequency != null }
    }

    /** Restore a full editor snapshot, including trailing rests and exact note spelling. */
    fun restoreNotes(snapshot: List<ScoreNote>) {
        require(snapshot.isNotEmpty() && snapshot.size <= ScoreParser.MAX_BEATS)
        items.clear()
        items.addAll(ScoreParser.completeMeasures(snapshot))
    }

    /** Keep the selected measure; delete every beat after it (whole measures in a 4/4 score). */
    fun removeAllMeasuresAfter(selectedBeat: Int): Int {
        require(selectedBeat in items.indices)
        val retainedBeats = ((selectedBeat / 16) + 1) * 16
        if (retainedBeats >= items.size) return 0
        val removed = items.size - retainedBeats
        items.subList(retainedBeats, items.size).clear()
        return removed
    }

    /** All-or-nothing octave transposition. Never silently clamp notes outside C1..B6. */
    fun transposeAllOctaves(direction: Int): Int {
        require(direction == -1 || direction == 1)
        val changes = items.mapIndexedNotNull { index, note ->
            if (note.frequency == null) return@mapIndexedNotNull null
            val parts = pitchParts(note.label) ?: error("音名を読み取れません: ${note.label}")
            val next = parts.third + direction
            check(next in 1..6) {
                "${note.label} を移動すると音域C1～B6を超えます。楽譜は変更していません"
            }
            index to ScoreParser.parse(note.label.dropLast(1) + next).single()
        }
        check(changes.isNotEmpty()) { "移動する音符がありません" }
        for ((index, value) in changes) items[index] = value
        return changes.size
    }

    /**
     * Insert one editing unit, shifting all later slots right.
     * Keep the 4/4 measure count intact: use trailing rests when possible,
     * otherwise extend by a whole measure (four beats) before shifting.
     * Never discard a pitched note at the end of the score.
     */
    fun insertRestAndShift(selectedBeat: Int, count: Int = 1): Boolean {
        require(count in listOf(1, 2, 4) && selectedBeat >= 0 && selectedBeat % count == 0 && selectedBeat + count <= items.size)
        val needNewMeasure = items.takeLast(count).any { it.frequency != null }
        if (needNewMeasure) {
            check(items.size + 16 <= ScoreParser.MAX_BEATS) {
                "末尾に音符があり、1024小節を超えるため休符を挿入できません"
            }
            appendRests(16)
        }
        repeat(count) { items.add(selectedBeat, ScoreNote("休符", null)) }
        repeat(count) { check(items.last().frequency == null); items.removeAt(items.lastIndex) }
        return needNewMeasure
    }

    /** Delete one editing unit, preserving the total bar count. */
    fun deleteBeatAndCloseGap(selectedBeat: Int, count: Int = 1) {
        require(count in listOf(1, 2, 4) && selectedBeat >= 0 && selectedBeat % count == 0 && selectedBeat + count <= items.size)
        items.subList(selectedBeat, selectedBeat + count).clear()
        repeat(count) { items.add(ScoreNote("休符", null)) }
    }

    fun toScoreText(): String {
        require(items.any { it.frequency != null }) { "音符を1つ以上配置してください" }
        return ScoreParser.serialize(items)
    }
}
