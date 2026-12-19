package org.example.voicepitchlooper

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import kotlin.math.log2

/** Fractional row in the descending B6..C1 table; row centres are integral. */
internal fun staffGameRangeRow(hz: Double): Double = 95.0 - (69.0 + 12.0 * log2(hz / 440.0))

/** Only runs while the reference table is visible and no reference tone is playing. */
internal class StaffGameRangePitchMonitor(
    private val onPitch: (Double?) -> Unit,
    private val onDone: (String?) -> Unit,
    private val noiseThresholdPercent: Int = 100
) {
    @Volatile private var running = false
    @Volatile var recording: RangeRecording? = null
    fun start() {
        running = true
        Thread({ capture() }, "utamaru-range-mic").start()
    }
    fun stop() { running = false }

    @SuppressLint("MissingPermission")
    private fun capture() {
        var mic: AudioRecord? = null
        var error: String? = null
        try {
            if (!running) return
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val rate = 48_000
            val block = 960
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "AudioRecord buffer: $min" }
            val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, block * 2 * 8))
            mic = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord initialization failed" }
            val detector = PitchDetector(downsampleFactor = 2, minHz = 30.0, maxHz = 2100.0,
                analysisRate = 24_000.0, minRms = staffGameMinRms(noiseThresholdPercent), yinThreshold = 0.20,
                yinFallbackThreshold = 0.30, analysisWindowSize = 2048, octaveCorrection = true, gameOctaveGuard = true)
            if (!running) return
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord start failed" }
            val pcm = ShortArray(block)
            var sinceUpdate = 0
            val frame = ShortArray(1920)
            var session: RangeRecording? = null
            while (running) {
                val amount = record.read(pcm, 0, minOf(block, 1920 - sinceUpdate), AudioRecord.READ_NON_BLOCKING)
                if (!running) break
                check(amount >= 0) { "AudioRecord read: $amount" }
                if (amount == 0) { Thread.sleep(4L); continue }
                if (sinceUpdate == 0) session = recording
                if (session != null) pcm.copyInto(frame, sinceUpdate, 0, amount)
                detector.push(pcm, amount)
                sinceUpdate += amount
                // Match the 40 ms training hop even when the recorder returns partial blocks.
                if (sinceUpdate == 1920) {
                    sinceUpdate = 0
                    val hz = detector.detect()
                    session?.append(frame, hz)
                    if (running) onPitch(hz)
                }
            }
        } catch (e: Exception) {
            if (running) error = e.message ?: e.javaClass.simpleName
        } finally {
            running = false
            try { mic?.stop() } catch (_: Exception) {}
            try { mic?.release() } catch (_: Exception) {}
            recording?.finish()
            onDone(error)
        }
    }
}
