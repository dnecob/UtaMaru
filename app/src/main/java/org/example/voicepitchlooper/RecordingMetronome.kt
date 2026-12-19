package org.example.voicepitchlooper

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.*

/** Sample-clocked quarter-note click stream. No UI timer controls the sound. */
internal class RecordingClickClock(bpm: Double, private val startSlot: Int, private val rate: Int = 48000) {
    private val period = rate * 60.0 / bpm
    private val phase = (startSlot % 4) / 4.0
    private val count = minOf((rate * .052).roundToInt(), (period / 3).toInt())
    private val click = Array(2) { k -> ShortArray(count) { i ->
        val env = minOf(i / (rate * .003), (count - 1 - i) / (rate * .007)).coerceIn(0.0, 1.0)
        val a = 2 * PI * (if (k == 0) 880.0 else 660.0) * i / rate
        ((sin(a) + .18 * sin(2 * a)) / 1.18 * 13500 * (.5 - .5 * cos(PI * env))).roundToInt().toShort()
    } }
    fun render(start: Long, out: ShortArray) {
        for (i in out.indices) {
            val frame = start + i
            var beat = floor(frame / period + phase).toLong()
            if (((beat + 1 - phase) * period).roundToLong() <= frame) beat++
            val onset = ((beat - phase) * period).roundToLong()
            val since = frame - onset
            val absoluteBeat = startSlot / 4 + beat
            out[i] = if (onset >= 0 && since in 0 until count.toLong()) click[if (absoluteBeat % 4L == 0L) 0 else 1][since.toInt()] else 0
        }
    }
}

internal class RecordingMetronome(private val device: AudioDeviceInfo, bpm: Double, startSlot: Int) {
    private val clock = RecordingClickClock(bpm, startSlot)
    @Volatile private var stopped = false
    private var worker: Thread? = null
    private val ready = java.util.concurrent.CountDownLatch(1)
    @Volatile private var beginClicks = false
    @Volatile private var activeGate: RecordingRouteGate? = null

    /** Open and warm the output before opening the capture clock. */
    fun prepare() {
        worker = Thread({ play() }, "editor-recording-click").also { it.start() }
        ready.await(2, java.util.concurrent.TimeUnit.SECONDS)
    }
    fun start() { beginClicks = true }
    fun stop() { stopped = true; activeGate?.close(); worker?.interrupt() }
    private fun play() {
        var output: AudioTrack? = null
        var gate: RecordingRouteGate? = null
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val minBytes = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minBytes > 0)
            val track = AudioTrack.Builder().setAudioAttributes(RecordingOutputRoute.attributes())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(minBytes, 3840)).build()
            output = track; check(track.state == AudioTrack.STATE_INITIALIZED)
            val route = RecordingRouteGate(track, device); gate = route; route.attach(); activeGate = route
            if (stopped) return
            track.play()
            val buffer = ShortArray(480)
            var at = 0L
            var warmup = 0L
            var confirmed = false
            while (!stopped) {
                val safe = route.refresh()
                if (safe && !confirmed) { confirmed = true; ready.countDown() }
                else if (!safe && (confirmed || warmup >= 48000L)) break
                val sounding = safe && beginClicks
                if (sounding) clock.render(at, buffer) else buffer.fill(0)
                var sent = 0
                while (!stopped && sent < buffer.size) {
                    val n = track.write(buffer, sent, buffer.size - sent, AudioTrack.WRITE_BLOCKING)
                    if (n <= 0) return
                    sent += n
                }
                if (sounding) at += sent else warmup += sent
            }
        } catch (_: Exception) {
            // Microphone recording must remain usable even if the output route fails.
        } finally {
            ready.countDown()
            gate?.close()
            activeGate = null
            try { output?.pause() } catch (_: Exception) {}
            try { output?.flush() } catch (_: Exception) {}
            try { output?.release() } catch (_: Exception) {}
        }
    }
}
