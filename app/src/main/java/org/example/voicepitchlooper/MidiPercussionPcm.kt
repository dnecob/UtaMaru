package org.example.voicepitchlooper

import android.content.Context
import android.media.AudioFormat
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Decode selected GM drums once before opening the mic. Runtime is PCM mixing only. */
internal class MidiPercussionPcm private constructor(
    private val mixer: MidiPercussionMixer
) {
    fun mix(output: DoubleArray, count: Int, clock: Long, advancing: Boolean,
            activity: MidiOutputActivity? = null) =
        mixer.mix(output, count, clock, advancing, activity)

    companion object {
        fun prepare(context: Context, plan: MidiPercussionPlan, useVelocity: Boolean,
                    stopped: () -> Boolean): MidiPercussionPcm? {
            val tracks = if (useVelocity) plan.normalVelocityTracks else plan.fixedVelocityTracks
            if (tracks.isEmpty() || stopped()) return null
            val frames = (plan.sourceEnd - plan.sourceStart) * 2L
            val runtime = Runtime.getRuntime()
            val free = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
            // Bound retained PCM and leave heap for the existing PSOLA allocation.
            // Never silently drop a selected drum part when native rendering is unavailable.
            val memoryLimit = minOf(64L * 1024 * 1024, free / 3L)
            require(frames > 0L && frames <= memoryLimit / (2L * tracks.size) &&
                plan.sourceEnd <= 24_000L * 60L * 60L) {
                context.getString(R.string.midi_percussion_memory_error)
            }
            val rendered = ArrayList<MidiPercussionMixer.Layer>(tracks.size)
            for (track in tracks) {
                if (stopped()) return null
                val samples = try {
                    decode(context, track.nativeMidi, plan.sourceStart * 2L, frames.toInt(), stopped)
                } catch (e: Exception) {
                    if (stopped()) return null
                    throw IllegalStateException(context.getString(R.string.midi_percussion_decode_error), e)
                } ?: return null
                rendered.add(MidiPercussionMixer.Layer(samples, track.gain))
            }
            return MidiPercussionPcm(MidiPercussionMixer(plan, rendered))
        }

        private fun decode(context: Context, midi: ByteArray, startFrame: Long, frames: Int,
                           stopped: () -> Boolean): ShortArray? {
            val file = File.createTempFile("utamaru_drums_", ".mid", context.cacheDir)
            var extractor: MediaExtractor? = null
            try {
                file.writeBytes(midi)
                if (stopped()) return null
                val ex = MediaExtractor().also { extractor = it }
                ex.setDataSource(file.absolutePath)
                // Same native raw MIDI renderer used by MidiBPreviewPcm. No speaker capture,
                // MediaPlayer output, permissions, or separate running audio clock.
                val track = (0 until ex.trackCount).firstOrNull {
                    ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "audio/raw"
                } ?: error("Native MIDI PCM track unavailable")
                val format = ex.getTrackFormat(track)
                val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                require(rate in 8000..192000 && channels in 1..2)
                require(!format.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                ex.selectTrack(track)
                val bytesPerFrame = channels * 2
                val buffer = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN)
                val output = ShortArray(frames)
                // Stream-convert to mono 48k PCM without retaining the native-rate source.
                // Resample at absolute positions, avoiding per-chunk rounding/drift.
                val resampler = MidiPercussionResampler(rate, startFrame, output)
                var decoded = false
                while (!stopped() && !resampler.finished) {
                    buffer.clear()
                    val size = ex.readSampleData(buffer, 0)
                    if (size < 0) break
                    require(size > 0 && size <= buffer.capacity() && size % bytesPerFrame == 0)
                    if (!decoded) {
                        val timeUs = ex.sampleTime.coerceAtLeast(0L)
                        resampler.beginAt((timeUs.toDouble() * rate / 1_000_000.0).roundToLong())
                    }
                    decoded = true
                    buffer.position(0); buffer.limit(size)
                    while (buffer.remaining() >= bytesPerFrame && !resampler.finished) {
                        val left = buffer.short.toInt()
                        val sample = if (channels == 2) (left + buffer.short.toInt()) / 2 else left
                        resampler.push(sample)
                    }
                    if (!ex.advance()) break
                }
                if (stopped()) return null
                check(decoded) { "Native MIDI renderer returned no PCM" }
                // Unwritten suffix is silence (the native synth may end after its last drum tail).
                return output
            } finally {
                try { extractor?.release() } finally { file.delete() }
            }
        }
    }
}

/** Streaming linear resampler on the absolute timeline. Pure Kotlin for host-side tests. */
internal class MidiPercussionResampler(private val rate: Int, startFrame: Long,
                                        private val output: ShortArray) {
    private var next = 0
    private var positionNumerator = startFrame * rate.toLong()
    private var sourceFrame = 0L
    private var previous = 0
    private var havePrevious = false
    val finished: Boolean get() = next >= output.size

    fun beginAt(frame: Long) { sourceFrame = frame }

    fun push(sample: Int) {
        val currentNumerator = sourceFrame * 48_000L
        if (!havePrevious) {
            // If the decoder starts later than zero, earlier target frames are silent.
            while (!finished && positionNumerator < currentNumerator) advance(0)
            previous = sample
        }
        while (!finished && positionNumerator <= currentNumerator) {
            val fraction = (positionNumerator - (currentNumerator - 48_000L)) / 48_000.0
            val value = if (!havePrevious) sample else
                (previous + (sample - previous) * fraction.coerceIn(0.0, 1.0)).roundToInt()
            advance(value)
        }
        previous = sample
        havePrevious = true
        sourceFrame++
    }

    private fun advance(sample: Int) {
        output[next++] = sample.coerceIn(-32768, 32767).toShort()
        positionNumerator += rate
    }
}

/** Compact playback clock -> original PCM range; no drum-only events in the score clock. */
internal class MidiPercussionMixer(plan: MidiPercussionPlan, private val layers: List<Layer>) {
    data class Layer(val samples: ShortArray, val gain: Double)
    private val starts = LongArray(plan.spans.size)
    private val sourceStarts = IntArray(plan.spans.size)
    private val ends = LongArray(plan.spans.size)
    private val length: Long
    init {
        require(plan.spans.isNotEmpty())
        var cursor = 0L
        for ((index, span) in plan.spans.withIndex()) {
            starts[index] = cursor
            val offset = (span.sourceStart - plan.sourceStart) * 2L
            require(offset >= 0L && span.length > 0 && offset + span.length * 2 <= (plan.sourceEnd - plan.sourceStart) * 2)
            sourceStarts[index] = offset.toInt()
            cursor += span.length * 2L
            ends[index] = cursor
        }
        length = cursor
        require(layers.all { it.samples.size.toLong() == (plan.sourceEnd - plan.sourceStart) * 2L })
    }

    fun mix(output: DoubleArray, count: Int, clock: Long, advancing: Boolean,
            activity: MidiOutputActivity? = null) {
        if (activity == null) {
            if (advancing) mixRange(output, 0, count, clock)
            return
        }
        // Same active spans as the pitched renderer, including repaired gaps.
        var offset = 0
        var position = clock
        while (offset < count) {
            val n = activity.runLengthAt(offset)
            if (activity.advancesAt(offset)) {
                mixRange(output, offset, n, position)
                position += n
            }
            offset += n
        }
    }

    private fun mixRange(output: DoubleArray, startOffset: Int, count: Int, clock: Long) {
        if (count == 0) return
        var local = clock % length
        var offset = 0
        var segment = ends.binarySearch(local).let { if (it >= 0) it + 1 else -it - 1 }
        while (offset < count) {
            val n = minOf((count - offset).toLong(), ends[segment] - local).toInt()
            val source = sourceStarts[segment] + (local - starts[segment]).toInt()
            for (layer in layers) {
                val pcm = layer.samples
                if (layer.gain == 1.0) {
                    for (i in 0 until n) output[startOffset + offset + i] += pcm[source + i].toDouble()
                } else {
                    val gain = layer.gain
                    for (i in 0 until n) output[startOffset + offset + i] += pcm[source + i] * gain
                }
            }
            offset += n; local += n
            if (local == length) { local = 0L; segment = 0 }
            else if (local == ends[segment]) segment++
        }
    }
}
