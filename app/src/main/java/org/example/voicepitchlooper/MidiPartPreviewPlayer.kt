package org.example.voicepitchlooper

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.File

/** Audition a solo part or the selected pitched parts via Android's GM MIDI renderer.
 * Solo mode retains non-volume controllers and true drum-channel sounds.
 * Runs file preparation off the UI thread; no microphone/DSP paths are touched.
 */
class MidiPartPreviewPlayer(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    private var finished = false // Accessed on the main thread only.
    private var player: MediaPlayer? = null
    private var previewFile: File? = null
    private var timeout: Runnable? = null
    private var positionPoll: Runnable? = null

    fun play(source: MidiScore, partId: Int, useVelocity: Boolean = true,
             onFinished: (Throwable?) -> Unit) {
        playFile(20_000L, onFinished) { source.preparePartNativeMidi(partId, useVelocity) }
    }

    fun playSelected(source: MidiScore, parts: Set<Int>, shift: Int, loop: MidiLoop?,
                     preview: MidiPreview, useVelocity: Boolean, seekPosition: Long? = null,
                     wrapAfterSeek: Boolean = true, onPosition: (Long, Boolean) -> Unit,
                     onFinished: (Throwable?) -> Unit) {
        val timeline = source.previewTimeline(loop, preview, seekPosition, wrapAfterSeek)
        var lastElapsed = 0L // Both native preview paths call back on the main thread.
        playFile(null, onFinished,
            onPosition = { elapsed ->
                lastElapsed = maxOf(lastElapsed, elapsed.toLong())
                onPosition(timeline.sourcePosition(lastElapsed), timeline.hasWrapRemaining(lastElapsed))
            },
            // Retain the presentation-clock path for short previews. Long songs use
            // the native player's media position rather than decoding the entire song into RAM.
            useShortPcm = timeline.durationMs <= 10_000L) {
            source.prepareSelectedNativeMidi(parts, shift, loop, preview, useVelocity, seekPosition, wrapAfterSeek)
        }
    }

    private fun playFile(limitMs: Long?, onFinished: (Throwable?) -> Unit,
                         onPosition: ((Int) -> Unit)? = null, useShortPcm: Boolean = false,
                         build: () -> ByteArray) {
        Thread({
            var file: File? = null
            try {
                val smf = build()
                if (stopped) return@Thread
                file = File.createTempFile("utamaru_midi_solo_", ".mid", context.cacheDir)
                file.writeBytes(smf)
                if (stopped) {
                    file.delete()
                    return@Thread
                }
                // Short previews can retain the AudioTrack presentation clock. Long
                // previews and unsupported renderers use MediaPlayer directly.
                if (useShortPcm && onPosition != null && MidiBPreviewPcm.play(file, { stopped }, onPosition)) {
                    file.delete()
                    handler.post { if (!stopped) finish(null, onFinished) }
                    return@Thread
                }
                handler.post {
                    if (stopped) {
                        file?.delete()
                        return@post
                    }
                    previewFile = file
                    try {
                        val mp = MediaPlayer()
                        player = mp
                        mp.setAudioAttributes(AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        mp.setOnPreparedListener { prepared ->
                            if (stopped || finished) return@setOnPreparedListener
                            try {
                                prepared.start()
                                if (onPosition != null) {
                                    val poll = object : Runnable {
                                        override fun run() {
                                            if (stopped || finished || player !== prepared) return
                                            val position = try { prepared.currentPosition } catch (_: Exception) { return }
                                            onPosition(position)
                                            handler.postDelayed(this, 10L)
                                        }
                                    }
                                    positionPoll = poll
                                    poll.run()
                                }
                                if (limitMs != null) {
                                    val end = Runnable { finish(null, onFinished) }
                                    timeout = end
                                    handler.postDelayed(end, limitMs)
                                }
                            } catch (e: Exception) { finish(e, onFinished) }
                        }
                        mp.setOnCompletionListener { finish(null, onFinished) }
                        mp.setOnErrorListener { _, what, extra ->
                            finish(IllegalStateException("端末のMIDI再生エラー ($what/$extra)"), onFinished)
                            true
                        }
                        mp.setDataSource(file!!.absolutePath)
                        mp.prepareAsync()
                    } catch (e: Exception) { finish(e, onFinished) }
                }
            } catch (e: Throwable) {
                file?.delete()
                handler.post { if (!stopped) finish(e, onFinished) }
            }
        }, "UtaMaruMidiSoloPrepare").apply { isDaemon = true; start() }
    }

    private fun cleanup() {
        timeout?.let { handler.removeCallbacks(it) }
        timeout = null
        positionPoll?.let { handler.removeCallbacks(it) }
        positionPoll = null
        player?.let { try { it.release() } catch (_: Exception) { } }
        player = null
        previewFile?.delete()
        previewFile = null
    }

    private fun finish(error: Throwable?, onFinished: (Throwable?) -> Unit) {
        if (finished || stopped) return
        finished = true
        cleanup()
        onFinished(error)
    }

    fun stop() {
        stopped = true
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else handler.post { cleanup() }
    }
}
