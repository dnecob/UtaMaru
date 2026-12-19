package org.example.voicepitchlooper

import android.media.AudioTimestamp
import android.media.AudioTrack

/** One clock per editor playback session. Only the writer polls AudioTrack timestamps. */
internal class EditorPresentationClock(private val origin: Long = 0L) {
    private class Anchor(val frame: Long, val ns: Long)
    @Volatile private var anchor: Anchor? = null
    @Volatile var written = origin
    private var last = origin // UI thread only

    fun capture(track: AudioTrack, stamp: AudioTimestamp): Boolean {
        val ok = try { track.getTimestamp(stamp) } catch (_: Exception) { false }
        if (ok) update(stamp.framePosition, stamp.nanoTime, System.nanoTime())
        return ok
    }

    fun update(frame: Long, ns: Long, now: Long) {
        // Keep the last good sample across brief timestamp outages.
        if (ns <= 0 || now - ns !in -100_000_000L..500_000_000L) return
        val end = written
        val absolute = end + (frame.toInt() - end.toInt()).toLong()
        if (absolute !in 0L..end) return
        val old = anchor
        if (old == null || ns > old.ns) anchor = Anchor(absolute, ns)
    }

    fun elapsed(track: AudioTrack?): Long {
        val head = try { track?.playbackHeadPosition } catch (_: Exception) { null }
        return if (head == null) last - origin else elapsedAt(head, System.nanoTime())
    }

    fun elapsedAt(head: Int, now: Long): Long {
        val sample = anchor
        val end = written
        val played = (end + (head - end.toInt()).toLong()).coerceIn(0L, end)
        last = ScorePlaybackClock.presentedFrame(end, last, played,
            sample?.frame, sample?.ns, now, 48_000)
        return last - origin
    }
}
