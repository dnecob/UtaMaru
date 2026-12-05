package org.example.voicepitchlooper

internal object ScorePlaybackClock {
    private const val FRAME_MASK = 0xffffffffL
    private const val FRAME_WRAP = 0x100000000L

    private fun unwrap(raw: Long, written: Long): Long {
        val frame = (written and FRAME_MASK.inv()) or (raw and FRAME_MASK)
        return if (frame > written && frame >= FRAME_WRAP) frame - FRAME_WRAP else frame
    }

    fun presentedFrame(
        written: Long, previous: Long, head: Long,
        timestampFrame: Long?, timestampNs: Long?, nowNs: Long, sampleRate: Int
    ): Long {
        val played = unwrap(head, written).coerceIn(0L, written)
        val age = if (timestampNs != null) nowNs - timestampNs else Long.MAX_VALUE
        // Reject uninitialized or stale timestamps. A valid timestamp may be
        // slightly in the future, so extrapolate in either direction.
        val position = if (timestampFrame != null && timestampNs != null &&
            timestampNs > 0L && age in -100_000_000L..500_000_000L) {
            val frame = unwrap(timestampFrame, written)
            if (frame in 0L..written) {
                // Do not extrapolate beyond frames actually consumed by AudioTrack
                // (e.g. during an underrun), even if a timestamp is still valid.
                (frame + age * sampleRate / 1_000_000_000L).coerceAtMost(played)
            } else played
        } else played
        return position.coerceIn(previous.coerceIn(0L, written), written)
    }
}
