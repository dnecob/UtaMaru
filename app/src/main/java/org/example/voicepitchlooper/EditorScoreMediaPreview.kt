package org.example.voicepitchlooper

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioTimestamp
import java.io.RandomAccessFile
import kotlin.math.roundToInt

/** Mix against the same rational sample clock as ScoreToneSynth, including its loop. */
internal class EditorScoreMediaMixer(bpm: Double, slots: Int, private val clipFrames: Long) {
    private val bpmUnits = scoreBpmUnits(bpm)
    private val slotUnits = 48_000L * 60 * SCORE_BPM_SCALE / ScoreParser.SLOTS_PER_QUARTER
    private val cycleUnits = slotUnits * slots
    private var bytes = ByteArray(0)

    fun mix(pcm: RandomAccessFile, out: ShortArray, firstSample: Long, offsetMs: Long) {
        if (bytes.size < out.size * 2) bytes = ByteArray(out.size * 2)
        // Reserve enough headroom for both tracks; no clipping or metronome.
        for (i in out.indices) out[i] = (out[i] * 0.60).roundToInt().toShort()
        val mediaStart = offsetMs * 48
        var at = 0
        while (at < out.size) {
            val phase = ((firstSample + at) * bpmUnits) % cycleUnits
            val frame = phase / bpmUnits
            val n = minOf((out.size - at).toLong(), (cycleUnits - phase + bpmUnits - 1) / bpmUnits)
            val lo = maxOf(frame, mediaStart)
            val hi = minOf(frame + n, mediaStart + clipFrames)
            if (hi > lo) {
                val count = (hi - lo).toInt()
                pcm.seek((lo - mediaStart) * 2)
                pcm.readFully(bytes, 0, count * 2)
                val target = at + (lo - frame).toInt()
                for (i in 0 until count) {
                    val media = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
                    out[target + i] = (out[target + i] + media * 0.50).roundToInt()
                        .coerceIn(-32768, 32767).toShort()
                }
            }
            at += n.toInt()
        }
    }
}

/** Normal score playback with an optional reference clip, on one output clock. */
internal class EditorScoreMediaPreview(
    private val clip: EditorMediaClip,
    offsetMs: Long,
    notes: List<ScoreNote>,
    bpm: Double,
    startBeat: Int,
    private val finished: (Exception?) -> Unit
) {
    private val synth = ScoreToneSynth(notes, bpm, initialBeat = startBeat)
    private val mixer = EditorScoreMediaMixer(bpm, notes.size, clip.frames)
    private val originSample = synth.sampleCount
    @Volatile private var mediaOffsetMs = offsetMs
    @Volatile private var stopped = false
    @Volatile private var track: AudioTrack? = null
    private val clock = EditorPresentationClock()

    fun setOffset(value: Long) { mediaOffsetMs = value }
    fun position() = synth.positionAtSample(originSample + clock.elapsed(track))
    fun stop() {
        stopped = true
        try { track?.pause() } catch (_: Exception) {}
    }
    fun start() { Thread({ run() }, "editor-score-media-preview").start() }

    private fun run() {
        var output: AudioTrack? = null
        var failure: Exception? = null
        try {
            if (stopped) return
            val rate = 48_000
            val minBuffer = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minBuffer > 0)
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(minBuffer, 480 * 2 * 4)).build()
            output = t
            check(t.state == AudioTrack.STATE_INITIALIZED)
            track = t
            val buffer = ShortArray(480)
            val stamp = AudioTimestamp()
            var nextPoll = 0L
            RandomAccessFile(clip.pcm, "r").use { pcm ->
                if (stopped) return
                t.play()
                while (!stopped) {
                    val first = synth.sampleCount
                    synth.render(buffer)
                    mixer.mix(pcm, buffer, first, mediaOffsetMs)
                    var sent = 0
                    while (!stopped && sent < buffer.size) {
                        val n = t.write(buffer, sent, buffer.size - sent, AudioTrack.WRITE_BLOCKING)
                        if (stopped) break
                        check(n > 0) { "Score/media playback write failed: $n" }
                        sent += n
                        clock.written += n
                        if (clock.written >= nextPoll) {
                            clock.capture(t, stamp)
                            nextPoll = clock.written + rate / 20 // 50 ms
                        }
                    }
                }
            }
        } catch (e: Exception) { if (!stopped) failure = e }
        finally {
            track = null
            try { output?.release() } catch (_: Exception) {}
            if (!stopped) finished(failure)
        }
    }
}
