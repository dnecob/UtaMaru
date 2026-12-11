package org.example.voicepitchlooper

import kotlin.math.roundToLong

/** Tenths of a BPM; canonicalize user and stored values at the boundary. */
internal const val SCORE_BPM_SCALE = 10L
internal fun scoreBpmUnits(bpm: Double): Long = (bpm * SCORE_BPM_SCALE).roundToLong()
internal fun normalizeScoreBpm(value: Double): Double {
    val finite = if (value.isFinite()) value else ScoreParser.DEFAULT_BPM.toDouble()
    return scoreBpmUnits(finite.coerceIn(ScoreParser.MIN_BPM.toDouble(), ScoreParser.MAX_BPM.toDouble())).toDouble() / SCORE_BPM_SCALE
}
internal fun formatScoreBpm(value: Double): String {
    val units = scoreBpmUnits(value)
    val fraction = (units % SCORE_BPM_SCALE).toString().trimEnd('0')
    return (units / SCORE_BPM_SCALE).toString() + if (fraction.isEmpty()) "" else ".$fraction"
}
internal fun parseScoreBpm(text: String): Double? {
    val value = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
    if (!value.isFinite() || value !in ScoreParser.MIN_BPM.toDouble()..ScoreParser.MAX_BPM.toDouble()) return null
    return normalizeScoreBpm(value)
}

/** The optional main-screen suffix is metadata, never part of the note sequence.
 * Whitespace before @ still represents rests; whitespace after the tempo is ignored. */
internal data class ScoreTextTempo(val scoreText: String, val bpm: Double?)
private val scoreTempoSuffixNumber = Regex("[0-9]+(?:\\.[0-9]+)?")
internal fun splitScoreTextTempo(input: String): ScoreTextTempo {
    val at = input.indexOf('@')
    if (at < 0) return ScoreTextTempo(input, null)
    val number = input.substring(at + 1).trim()
    val bpm = if (scoreTempoSuffixNumber.matches(number)) parseScoreBpm(number) else null
    require(bpm != null) { "末尾の@の後に10～200のBPMを入力してください（例：@80.1）" }
    return ScoreTextTempo(input.substring(0, at), bpm)
}
