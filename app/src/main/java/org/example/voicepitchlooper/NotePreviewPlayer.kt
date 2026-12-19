package org.example.voicepitchlooper

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioTimestamp
import android.util.Log
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.pow

/**
 * 1-second note preview. Continuous phase during drag, with additional audible
 * harmonics for small phone speakers that cannot reproduce C1-C3 fundamentals.
 * No pause/flush on each note: stopping the track can create clicking noises.
 */
class NotePreviewPlayer(@Suppress("UNUSED_PARAMETER") context: Context) : AutoCloseable {
    private val lock = java.lang.Object()
    @Volatile private var closed = false
    private var requestedHz: Double? = null
    private var expiresAtNs = 0L
    private var scoreSynth: ScoreToneSynth? = null
    @Volatile private var scoreBeat = 0
    @Volatile private var scorePosition = 0.0

    // Only the editor reads this clock. Keep the existing timestamp-based
    // score position for other callers, and never change audio rendering.
    private class EditorScoreHead(
        val track: AudioTrack,
        val synth: ScoreToneSynth,
        val originFrame: Long,
        val originSample: Long
    ) {
        val clock = EditorPresentationClock(originFrame)
        fun position() = synth.positionAtSample(originSample + clock.elapsed(track))
    }
    @Volatile private var editorScoreHead: EditorScoreHead? = null

    fun startScore(notes: List<ScoreNote>, bpm: Double, startBeat: Int = 0) {
        val synth = ScoreToneSynth(notes, bpm, initialBeat = startBeat)
        synchronized(lock) {
            if (closed) return
            requestedHz = null
            scoreBeat = startBeat
            scorePosition = startBeat.toDouble()
            editorScoreHead = null
            scoreSynth = synth
            lock.notifyAll()
        }
    }

    fun stopScore() {
        synchronized(lock) {
            editorScoreHead = null
            scoreSynth = null
            requestedHz = null
            lock.notifyAll()
        }
    }

    fun currentScoreBeat(): Int = scoreBeat
    fun currentScorePosition(): Double = scorePosition

    /** Editor animation only: sample the playback head directly on each UI frame. */
    fun currentEditorScorePosition(): Double {
        val clock = editorScoreHead ?: return scorePosition
        val position = clock.position()
        // A stop/start/seek may have replaced the session while reading the head.
        return if (editorScoreHead === clock) position else scorePosition
    }
    private val worker = Thread({ audioLoop() }, "utamaru-note-preview").apply {
        isDaemon = true
        start()
    }

    fun play(hz: Double, durationMs: Int = 1000) {
        if (hz !in 30.0..2500.0 || closed) return
        synchronized(lock) {
            if (closed) return
            editorScoreHead = null
            scoreSynth = null
            requestedHz = hz
            expiresAtNs = System.nanoTime() + durationMs.coerceIn(20, 10_000) * 1_000_000L
            lock.notifyAll()
        }
    }

    fun silence() {
        synchronized(lock) {
            requestedHz = null
            lock.notifyAll()
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            requestedHz = null
            editorScoreHead = null
            scoreSynth = null
            lock.notifyAll()
        }
        worker.interrupt()
    }

    private fun audioLoop() {
        // Keep audio rendering independent from redraws and touch handling.
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        val sampleRate = 48_000
        val block = 480 // 10 ms; allows pitch changes to be heard quickly
        var track: AudioTrack? = null
        try {
            val minBytes = AudioTrack.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minBytes > 0) { "AudioTrack unsupported" }
            val output = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(minBytes, block * 2 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = output
            // Leave routing to Android's media policy so wired and Bluetooth
            // headphones can be used for score playback and note previews.
            // A low note can be inaudible on the phone's small speaker even at full PCM level.
            // Use the MEDIA volume control and an audible overtone-rich timbre.
            output.setVolume(0.65f)

            val pcm = ShortArray(block)
            var phase = 0.0
            var currentHz = 0.0
            var gain = 0.0
            val weights = DoubleArray(10)
            // Start once and output silence between previews to avoid clicks on low notes.
            output.play()
            // AudioTrack stays alive between previews. Count every submitted frame,
            // including idle silence, so a new score has an exact track-frame origin.
            var writtenFrames = 0L
            var activeScore: ScoreToneSynth? = null
            var activeEditorHead: EditorScoreHead? = null
            var scoreStartFrame = 0L
            var scoreStartSample = 0L
            var lastPresentedFrame = 0L
            val timestamp = AudioTimestamp()

            fun writeBlock() {
                var offset = 0
                while (offset < pcm.size && !closed) {
                    val wrote = output.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                    if (wrote < 0) throw IllegalStateException("AudioTrack write failed: $wrote")
                    if (wrote == 0) continue
                    offset += wrote
                    writtenFrames += wrote // Mono PCM16: one short per frame.
                }
            }

            while (!closed) {
                val score = synchronized(lock) { scoreSynth }
                if (score !== activeScore) {
                    activeScore = score
                    scoreStartFrame = writtenFrames
                    scoreStartSample = score?.sampleCount ?: 0L
                    activeEditorHead = score?.let {
                        EditorScoreHead(output, it, scoreStartFrame, scoreStartSample)
                    }
                    synchronized(lock) {
                        if (scoreSynth === score) editorScoreHead = activeEditorHead
                    }
                }
                if (score != null) {
                    score.render(pcm)
                    writeBlock()
                    val clock = checkNotNull(activeEditorHead).clock
                    clock.written = writtenFrames
                    // A rendered/written frame may still be in the output queue.
                    // Prefer the hardware presentation timestamp; use the playback
                    // head when a timestamp is not yet available on this device.
                    val hasTimestamp = clock.capture(output, timestamp)
                    val now = System.nanoTime()
                    val presented = ScorePlaybackClock.presentedFrame(
                        writtenFrames, lastPresentedFrame,
                        output.playbackHeadPosition.toLong(),
                        if (hasTimestamp) timestamp.framePosition else null,
                        if (hasTimestamp) timestamp.nanoTime else null,
                        now, sampleRate
                    )
                    lastPresentedFrame = presented
                    val elapsed = (presented - scoreStartFrame).coerceAtLeast(0L)
                    // A stop/seek can replace the synth during a blocking write.
                    // Never publish the old score's position into the new session.
                    synchronized(lock) {
                        if (scoreSynth === score) {
                            if (elapsed > 0L) {
                                val audibleSample = scoreStartSample + elapsed
                                scoreBeat = score.beatAt(audibleSample)
                                scorePosition = score.positionAtSample(audibleSample)
                            }
                        }
                    }
                    continue
                }
                val hz = synchronized(lock) {
                    if (System.nanoTime() >= expiresAtNs) requestedHz = null
                    requestedHz
                }
                if (hz != null && currentHz == 0.0) currentHz = hz
                val desiredGain = if (hz != null) 1.0 else 0.0
                val desiredHz = hz ?: currentHz
                // Compute spectral weights once per 10ms block, not on the audio thread's
                // every sample. A gentle virtual-speaker high-pass model favors overtones.
                val weightingHz = if (desiredHz > 0.0) desiredHz else 220.0
                var totalWeight = 0.0
                for (h in 1..weights.size) {
                    val partialHz = weightingHz * h
                    val bassResponse = (partialHz * partialHz) / (partialHz * partialHz + 190.0 * 190.0)
                    val highRolloff = 1.0 / (1.0 + (partialHz / 2300.0).pow(4.0))
                    val w = bassResponse * highRolloff / h.toDouble().pow(0.72)
                    weights[h - 1] = w
                    totalWeight += w
                }
                for (i in pcm.indices) {
                    // Phase is never reset, including when dragging C3 -> C#3 -> D3.
                    currentHz += (desiredHz - currentHz) / 384.0
                    phase += 2.0 * PI * currentHz / sampleRate
                    if (phase >= 2.0 * PI) phase -= 2.0 * PI
                    val rate = if (desiredGain > gain) 1.0 / 480.0 else 1.0 / 960.0
                    gain = if (desiredGain > gain) (gain + rate).coerceAtMost(1.0)
                           else (gain - rate).coerceAtLeast(0.0)
                    if (gain <= 0.0) {
                        pcm[i] = 0
                    } else {
                        var wave = 0.0
                        for (h in 1..weights.size) wave += sin(phase * h) * weights[h - 1]
                        // Normalize peak sum to avoid clipping while the low fundamental
                        // is reconstructed perceptually from the upper harmonics.
                        val signal = wave / totalWeight.coerceAtLeast(1.0e-8)
                        pcm[i] = (signal * 27000.0 * gain).toInt()
                            .coerceIn(-32768, 32767).toShort()
                    }
                }
                writeBlock()
            }
        } catch (e: Exception) {
            if (!closed) Log.w("UtaMaru", "Note preview unavailable", e)
        } finally {
            editorScoreHead = null
            try { track?.stop() } catch (_: Exception) { }
            try { track?.release() } catch (_: Exception) { }
        }
    }
}
