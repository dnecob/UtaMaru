package org.example.voicepitchlooper

import android.content.Context

internal data class EditorMediaSavedScore(
    val notes: List<ScoreNote>, val bpm: Double, val offsetMs: Long, val positionLocked: Boolean
)

/** Separate from training BGM settings; the caller saves only on explicit Apply. */
internal class EditorMediaScoreStore(context: Context) {
    private val prefs = context.getSharedPreferences("utamaru_editor_media_scores_v1", Context.MODE_PRIVATE)

    fun save(key: String, score: String, bpm: Double, offsetMs: Long, positionLocked: Boolean) {
        // A single preference value keeps notes, tempo and alignment in one snapshot.
        val record = encode(score, bpm, offsetMs, positionLocked)
        check(prefs.edit().putString(key, record).commit()) { "Media score save failed" }
    }

    fun load(key: String): EditorMediaSavedScore? = decode(prefs.getString(key, null))
    fun savedKeys(): Set<String> = prefs.all.keys.toSet()
    fun removeSaved(keys: Set<String>): Set<String> = removeSavedMediaPreferences(prefs, keys)

    companion object {
        internal fun encode(score: String, bpm: Double, offsetMs: Long, positionLocked: Boolean): String =
            "1\n${normalizeScoreBpm(bpm)}\n$offsetMs\n${if (positionLocked) 1 else 0}\n$score"

        internal fun decode(record: String?): EditorMediaSavedScore? {
            if (record == null) return null
            return runCatching {
                val fields = record.split('\n', limit = 5)
                require(fields.size == 5 && fields[0] == "1")
                val bpm = requireNotNull(parseScoreBpm(fields[1]))
                val offset = fields[2].toLong()
                require(fields[3] == "0" || fields[3] == "1")
                // Do not trim: trailing and leading spaces are rests.
                val notes = ScoreParser.parseCompleteMeasures(fields[4])
                EditorMediaSavedScore(notes, bpm, offset, fields[3] == "1")
            }.getOrNull()
        }
    }
}
