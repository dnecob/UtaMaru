package org.example.voicepitchlooper

import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper

/** Only drives the display. Never drives audio writes, recording start or loop timing. */
internal class AudioPresentationPoll(
    private val track: AudioTrack,
    private val sampleRate: Int,
    private val maxFrames: Long,
    private val onPosition: (Long) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val timestamp = AudioTimestamp()
    @Volatile private var stopped = false
    private var lastQuery = Long.MIN_VALUE
    private var anchorFrame = 0L
    private var anchorNs = 0L
    private var lastPosition = 0L
    private val poll = object : Runnable {
        override fun run() {
            if (stopped) return
            val position = try {
                val head = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
                val now = System.nanoTime()
                // AudioTrack recommends polling the hardware timestamp infrequently,
                // then interpolating against CLOCK_MONOTONIC between updates.
                if (lastQuery == Long.MIN_VALUE || now - lastQuery >= 100_000_000L) {
                    lastQuery = now
                    if ((try { track.getTimestamp(timestamp) } catch (_: Exception) { false }) && timestamp.nanoTime > 0L &&
                        timestamp.framePosition in 0L..maxFrames) {
                        anchorFrame = timestamp.framePosition
                        anchorNs = timestamp.nanoTime
                    }
                }
                val current = if (anchorNs != 0L && now - anchorNs in -500_000_000L..500_000_000L) {
                    presentedFrames(anchorFrame, anchorNs, now, sampleRate, maxFrames)
                } else head.coerceIn(0L, maxFrames)
                // Do not count backwards if the driver updates its timestamp.
                maxOf(lastPosition, current).also { lastPosition = it }
            } catch (_: Exception) { return }
            if (stopped) return
            if (position > 0L) onPosition(position)
            if (!stopped) handler.postDelayed(this, 10L)
        }
    }
    fun start() { handler.post(poll) }
    fun stop() { stopped = true; handler.removeCallbacks(poll) }
}

internal fun presentedFrames(anchorFrame: Long, anchorNs: Long, nowNs: Long,
                             rate: Int, maxFrames: Long): Long =
    (anchorFrame + Math.floorDiv((nowNs - anchorNs) * rate, 1_000_000_000L)).coerceIn(0L, maxFrames)
