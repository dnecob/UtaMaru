package org.example.voicepitchlooper

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/** Short A/B auditions. Decode with the Android MIDI renderer and use its PCM output clock. */
internal object MidiBPreviewPcm {
    /** False means no sound was started: caller can use the original MediaPlayer path. */
    fun play(file: File, stopped: () -> Boolean, onPosition: (Int) -> Unit): Boolean {
        var output: AudioTrack? = null
        var poll: AudioPresentationPoll? = null
        var started = false
        try {
            val extractor = MediaExtractor()
            val data = ByteArrayOutputStream()
            val rate: Int
            val channels: Int
            try {
                extractor.setDataSource(file.absolutePath)
                val index = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "audio/raw"
                } ?: return false
                val format = extractor.getTrackFormat(index)
                rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (rate !in 8000..192000 || channels !in 1..2 ||
                    (format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                     format.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT)) return false
                extractor.selectTrack(index)
                val buffer = ByteBuffer.allocateDirect(256 * 1024)
                val chunk = ByteArray(buffer.capacity())
                val limit = rate * channels * 2 * 20 // Short preview only, plus native synth tail.
                while (!stopped()) {
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    if (size == 0 || size > chunk.size || data.size() + size > limit) return false
                    buffer.position(0); buffer.limit(size); buffer.get(chunk, 0, size)
                    data.write(chunk, 0, size)
                    if (!extractor.advance()) break
                }
            } finally { extractor.release() }
            if (stopped()) return true
            val pcm = data.toByteArray()
            val frameBytes = channels * 2
            if (pcm.isEmpty() || pcm.size % frameBytes != 0) return false
            val total = (pcm.size / frameBytes).toLong()
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(pcm.size).setTransferMode(AudioTrack.MODE_STATIC).build()
            output = track
            if (track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) != pcm.size ||
                track.state != AudioTrack.STATE_INITIALIZED) return false
            if (stopped()) return true
            track.play()
            started = true
            poll = AudioPresentationPoll(track, rate, total) { frames ->
                if (!stopped()) onPosition((frames * 1000L / rate).toInt())
            }.also { it.start() }
            val deadline = SystemClock.elapsedRealtime() + total * 1000L / rate + 3000L
            while (!stopped() && (track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL) < total) {
                check(SystemClock.elapsedRealtime() < deadline) { "MIDI preview playback stalled" }
                Thread.sleep(10L)
            }
            return true
        } catch (e: Exception) {
            if (started && !stopped()) throw e
            return started || stopped()
        } finally {
            poll?.stop()
            try { output?.stop() } catch (_: Exception) { }
            try { output?.release() } catch (_: Exception) { }
        }
    }
}
