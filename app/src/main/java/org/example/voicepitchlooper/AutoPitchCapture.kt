package org.example.voicepitchlooper

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock

/** Capture exactly one second of mono PCM, release mic, then estimate median F0. */
internal class AutoPitchCapture(private val onDone: (Double?) -> Unit) {
    @Volatile private var cancelled = false
    private var worker: Thread? = null

    fun start() {
        check(worker == null)
        worker = Thread({ capture() }, "utamaru-auto-pitch").also { it.start() }
    }
    fun cancel() { cancelled = true; worker?.interrupt() }

    @SuppressLint("MissingPermission")
    private fun capture() {
        var mic: AudioRecord? = null
        var pcm: ShortArray? = null
        try {
            if (cancelled) return
            val rate = AutoPitchRange.RATE
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0)
            val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, AutoPitchRange.HOP * 2 * 8))
            mic = record
            check(record.state == AudioRecord.STATE_INITIALIZED)
            if (cancelled) return
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val data = ShortArray(rate)
            val deadline = SystemClock.elapsedRealtime() + 4_000L
            var offset = 0
            while (!cancelled && offset < data.size) {
                check(SystemClock.elapsedRealtime() < deadline)
                val read = record.read(data, offset, minOf(AutoPitchRange.HOP, data.size - offset),
                    AudioRecord.READ_NON_BLOCKING)
                check(read >= 0)
                if (read == 0) Thread.sleep(4L) else offset += read
            }
            if (!cancelled && offset == data.size) pcm = data
        } catch (_: Exception) {
            // A failed/aborted recording must never replace a registered voice.
        } finally {
            try { mic?.stop() } catch (_: Exception) {}
            try { mic?.release() } catch (_: Exception) {}
        }
        if (!cancelled) {
            val hz = runCatching { pcm?.let(AutoPitchRange::registeredHz) }.getOrNull()
            if (!cancelled) onDone(hz)
        }
    }
}
