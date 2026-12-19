package org.example.voicepitchlooper

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.RandomAccessFile
import kotlin.math.roundToInt

/** Immutable snapshot; the audio worker never reads the mutable editor model. */
internal data class EditorRepeatSelection(
    val slot: Int,
    val notes: List<ScoreNote>,
    val bpm: Double,
    val offsetMs: Long
)

/** One selected grid cell, using the score's exact 48 kHz clock. */
internal object EditorRepeatPcm {
    private const val RATE = 48_000
    private const val EDGE = 144 // 3 ms media edge fade to avoid repeat clicks

    fun frameAt(slot: Int, bpm: Double): Long {
        val units = scoreBpmUnits(bpm)
        val denominator = RATE * 60L * SCORE_BPM_SCALE / ScoreParser.SLOTS_PER_QUARTER
        return (slot * denominator + units - 1) / units
    }

    fun render(pcm: RandomAccessFile, clipFrames: Long, selection: EditorRepeatSelection): ShortArray {
        require(selection.slot >= 0 && selection.notes.size in listOf(1, 2, 4))
        val first = frameAt(selection.slot, selection.bpm)
        val end = frameAt(selection.slot + selection.notes.size, selection.bpm)
        val out = ShortArray((end - first).toInt())
        // Render only the selected notes. ScoreToneSynth supplies the normal
        // score timbre and its own short note fades, including actual rests.
        ScoreToneSynth(selection.notes, selection.bpm).render(out)
        for (i in out.indices) out[i] = (out[i] * 0.60).roundToInt().toShort()
        // Positive offsets delay media; samples outside its bounds are silent.
        val mediaStart = selection.offsetMs * 48L
        val lo = maxOf(first, mediaStart)
        val hi = minOf(end, mediaStart + clipFrames)
        if (hi > lo) {
            val count = (hi - lo).toInt()
            val bytes = ByteArray(count * 2)
            pcm.seek((lo - mediaStart) * 2)
            pcm.readFully(bytes)
            val target = (lo - first).toInt()
            for (i in 0 until count) {
                val media = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
                val at = target + i
                val edgeGain = minOf(1.0, at.toDouble() / EDGE, (out.lastIndex - at).toDouble() / EDGE)
                out[at] = (out[at] + media * 0.50 * edgeGain).roundToInt()
                    .coerceIn(-32768, 32767).toShort()
            }
        }
        return out
    }
}

/** No score-follow callback: repeat playback leaves the selection and viewport alone. */
internal class EditorSelectionRepeat(
    private val clip: EditorMediaClip,
    initial: EditorRepeatSelection,
    private val finished: (Exception?) -> Unit
) {
    @Volatile private var requested = initial
    @Volatile private var stopped = false
    @Volatile private var track: AudioTrack? = null

    fun update(selection: EditorRepeatSelection) { requested = selection }
    fun start() { Thread({ run() }, "editor-selection-repeat").start() }
    fun stop() {
        stopped = true
        try { track?.pause() } catch (_: Exception) {}
    }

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
            RandomAccessFile(clip.pcm, "r").use { pcm ->
                var active: EditorRepeatSelection? = null
                var loop = ShortArray(0)
                var at = 0
                while (!stopped) {
                    val next = requested
                    if (next != active) {
                        // Cache only this cell (at most six seconds), not the entire clip.
                        val replacement = EditorRepeatPcm.render(pcm, clip.frames, next)
                        if (stopped) break
                        if (requested != next) continue // a newer touch arrived during rendering
                        if (active != null) {
                            t.pause()
                            t.flush() // don't play old queued notes after an edit/seek
                        }
                        loop = replacement
                        at = 0
                        active = next
                        if (stopped) break
                        t.play()
                    }
                    val count = minOf(480, loop.size - at)
                    val n = t.write(loop, at, count, AudioTrack.WRITE_BLOCKING)
                    if (stopped) break
                    check(n > 0) { "Selection repeat write failed: $n" }
                    at += n
                    if (at == loop.size) at = 0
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
