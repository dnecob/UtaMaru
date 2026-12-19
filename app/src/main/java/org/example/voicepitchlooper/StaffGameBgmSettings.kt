package org.example.voicepitchlooper

internal val STAFF_GAME_COUNT_OPTIONS = listOf(0, 4, 8)
internal fun staffGameValidCount(value: Int): Int? = value.takeIf { it in STAFF_GAME_COUNT_OPTIONS }

/** Nullable count supports existing song records written before count persistence. */
internal data class StaffGameSavedScore(
    val notes: List<ScoreNote>, val bpm: Double, val offsetMs: Long, val countInBeats: Int? = null,
    val bgaTransparency: Int = 50,
    val audioKey: String? = null, val audioFile: StaffGameBgmFile? = null, val audioStartMs: Long = 0L
)
internal data class StaffGameResolvedSettings(
    val notes: List<ScoreNote>, val bpm: Double, val offsetMs: Long, val countInBeats: Int
)

internal fun staffGameNeedsScoreConfirmation(
    hasCurrentBgm: Boolean, current: List<ScoreNote>, saved: List<ScoreNote>
): Boolean = !hasCurrentBgm && current != saved

internal fun staffGameEditedSinceEntry(
    entryNotes: List<ScoreNote>, entryBpm: Double, currentNotes: List<ScoreNote>, currentBpm: Double
): Boolean = entryNotes != currentNotes || entryBpm != currentBpm

internal fun staffGameResolveBgmSettings(
    currentNotes: List<ScoreNote>, currentBpm: Double, currentCount: Int, commonCount: Int,
    saved: StaffGameSavedScore?, replaceScore: Boolean
): StaffGameResolvedSettings = StaffGameResolvedSettings(
    notes = if (replaceScore && saved != null) saved.notes else currentNotes,
    bpm = saved?.bpm ?: currentBpm,
    offsetMs = saved?.offsetMs ?: 0L,
    countInBeats = if (saved == null) currentCount else saved.countInBeats ?: commonCount
)
