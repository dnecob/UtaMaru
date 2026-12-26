package org.example.voicepitchlooper

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.AudioTimestamp
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.view.Surface
import kotlin.math.roundToLong
import kotlin.math.floor
import kotlin.math.log2

/** Timing shared by the moving score and the captured pitch trace. Time is in seconds. */
internal class StaffGameTiming(bpm: Double, val slotCount: Int, val countInBeats: Int,
    tolerancePercent: Int = 3, bgmOffsetMs: Long = 0L) {
    init { require(bpm > 0 && slotCount > 0 && countInBeats in listOf(0, 4, 8) && tolerancePercent in 1..15) }
    // Freeze the difficulty at the beginning of each play. The trace and score
    // must use exactly the same range, even when viewing an old result.
    val pitchToleranceRatio = 1.0 + tolerancePercent / 100.0
    val beatSeconds = 60.0 / bpm
    val slotSeconds = beatSeconds / 4.0
    val countSeconds = countInBeats * beatSeconds
    // Negative BGM offsets add real pre-roll after the optional count-in.
    // Slot zero is the score start, not the start of the BGM.
    val bgmLeadSeconds = if (bgmOffsetMs < 0L) -bgmOffsetMs.toDouble() / 1000.0 else 0.0
    val leadSeconds = countSeconds + bgmLeadSeconds
    val endSeconds = leadSeconds + slotCount * slotSeconds
    // Use the same capture clock as the moving score, not a separate UI timer.
    fun remainingCount(seconds: Double): Int = if (countInBeats == 0 || seconds >= countSeconds) 0 else
        (countInBeats - floor(seconds.coerceAtLeast(0.0) / beatSeconds + 1e-9).toInt())
            .coerceIn(1, countInBeats)
    fun slotAt(seconds: Double) = (seconds - leadSeconds) / slotSeconds
    fun translationAt(seconds: Double, barX: Double, firstNoteX: Double, slotPixels: Int) =
        barX - firstNoteX - slotAt(seconds) * slotPixels
}

/** Keep the measured fundamental frequency, not a quantized MIDI note. */
internal data class StaffGamePitchSpan(
    val startSlot: Double, val endSlot: Double, val hz: Double, val matchesTarget: Boolean
)

/** Symmetric musical interval: [target / ratio, target * ratio).
 * The range may overlap adjacent notes at relaxed difficulty, intentionally.
 * Only the actual score note at this instant is judged. */
internal fun staffGamePitchMatches(hz: Double, targetHz: Double?, ratio: Double): Boolean {
    if (!hz.isFinite() || hz <= 0.0 || targetHz == null || !targetHz.isFinite() || targetHz <= 0.0) return false
    return hz >= targetHz / ratio && hz < targetHz * ratio
}

/** Convert fractional semitones to the existing grand-staff notehead geometry.
 * Sharps use the same height as their natural note in this particular editor. */
internal fun staffGamePitchY(hz: Double, midiY: (Int) -> Float): Float {
    val midi = 69.0 + 12.0 * log2(hz / 440.0)
    val below = floor(midi).toInt()
    val fraction = (midi - below).toFloat()
    val a = midiY(below)
    return a + (midiY(below + 1) - a) * fraction
}

/** Split a 40ms sample at every crossed score-slot boundary so its colour
 * is based on the target actually occupying that portion of the timeline. */
internal fun appendStaffGamePitch(
    trace: MutableList<StaffGamePitchSpan>, timing: StaffGameTiming,
    from: Double, to: Double, hz: Double?, targetAt: (Int) -> Double?
) {
    if (hz == null || !hz.isFinite() || hz <= 0.0) return
    var start = timing.slotAt(from).coerceIn(0.0, timing.slotCount.toDouble())
    val end = timing.slotAt(to).coerceIn(0.0, timing.slotCount.toDouble())
    while (start < end) {
        val slot = floor(start).toInt()
        val stop = minOf(end, slot + 1.0)
        val target = targetAt(slot)
        // Keep voiced rests visible. A null target never matches or scores.
        val match = staffGamePitchMatches(hz, target, timing.pitchToleranceRatio)
        val last = trace.lastOrNull()
        if (last != null && last.hz == hz && last.matchesTarget == match &&
            kotlin.math.abs(last.endSlot - start) < 1e-8) {
            trace[trace.lastIndex] = last.copy(endSlot = stop)
        } else {
            trace.add(StaffGamePitchSpan(start, stop, hz, match))
        }
        start = stop
    }
}

/** Score pitched notes only. A missed note still counts against the score on the
 * timeline. Lead-in is excluded; intervals crossing slots are split exactly. */
internal fun staffGameMatchedSlots(
    timing: StaffGameTiming, from: Double, to: Double, hz: Double?,
    targetAt: (Int) -> Double?
): Double {
    val voiced = hz != null && hz.isFinite() && hz > 0.0
    var start = timing.slotAt(from).coerceIn(0.0, timing.slotCount.toDouble())
    val end = timing.slotAt(to).coerceIn(0.0, timing.slotCount.toDouble())
    var matched = 0.0
    while (start < end) {
        val slot = floor(start).toInt()
        val stop = minOf(end, slot + 1.0)
        val target = targetAt(slot)
        val correct = target != null && voiced && staffGamePitchMatches(hz!!, target, timing.pitchToleranceRatio)
        if (correct) matched += stop - start
        start = stop
    }
    return matched
}

/** The playback head may be ahead of audible output. Prefer an Android presentation
 * timestamp; for routes without one, use a conservative head-based delay. */
internal fun staffGameCountPresentedFrames(
    head: Long, nowNs: Long, anchorFrame: Long?, anchorNs: Long,
    rate: Int, leadFrames: Long, fallbackDelayFrames: Long
): Long {
    val estimated = if (anchorFrame != null) {
        anchorFrame + Math.floorDiv((nowNs - anchorNs) * rate, 1_000_000_000L)
    } else {
        head - fallbackDelayFrames
    }
    return minOf(head, estimated).coerceIn(0L, leadFrames)
}

/** 100% preserves the original game-only input threshold. */
internal fun staffGameMinRms(thresholdPercent: Int): Double =
    0.006 * (thresholdPercent.coerceIn(50, 500) / 100.0)

// Keep the original lookahead for rests and hops straddling a rest boundary.
internal fun staffGameFullyScored(timing: StaffGameTiming, targets: DoubleArray,
                                 from: Double, to: Double): Boolean {
    val first = floor(timing.slotAt(from) + 1e-9).toInt()
    val last = kotlin.math.ceil(timing.slotAt(to) - 1e-9).toInt() - 1
    if (first < 0 || last < first || last >= targets.size) return false
    for (i in first..last) if (targets[i] <= 0.0) return false
    return true
}

internal class StaffGameAttackFilter(private val emit: (Double, Double, Double?) -> Unit) {
    private var last: Double? = null
    private var pending: Double? = null
    private var start = 0.0
    private var end = 0.0

    fun push(from: Double, to: Double, hz: Double?, scored: Boolean = false) {
        val low = pending
        if (low != null) {
            val fixed = if (hz != null && hz / low in 1.86..2.15) low * 2 else low
            emit(start, end, fixed)
            last = fixed
            pending = null
        }
        val prior = last
        if (!scored && hz != null && (prior == null || prior / hz in 1.86..2.15)) {
            pending = hz
            start = from
            end = to
        } else {
            emit(from, to, hz)
            last = hz
        }
    }

    fun finish() {
        pending?.let { emit(start, end, it) }
        pending = null
    }
}

/** Game-only input. Reuse the tuned staff pitch detector without changing editor recording. */
internal class StaffGamePitchCapture(
    private val context: Context,
    private val bpm: Double,
    private val timing: StaffGameTiming,
    private val onPitch: (Double, Double, Double?) -> Unit,
    private val scoreTargets: DoubleArray,
    private val onDone: (String?) -> Unit,
    private val bgm: StaffGameBgm? = null,
    private val noiseThresholdPercent: Int = 100,
    private val bgaSurface: Surface? = null,
    private val preparedVideo: StaffVideoPreparation? = null,
    private val onVideoFrame: (Boolean) -> Unit = {},
    private val onVideoSize: (Int, Int) -> Unit = { _, _ -> },
    private val recording: TrainingRecording? = null,
    private val useEchoCanceler: Boolean = false,
    private val onEchoUnavailable: () -> Unit = {},
    private val onVideoFallback: () -> Unit = {}
) {
    companion object {
        private const val RATE = 48_000
        private const val BLOCK = 960 // 20 ms
        private const val HOP = 1920 // 40 ms per pitch update
        private const val WINDOW = 2048 // 24 kHz (~85 ms)
        private const val COUNT_TAIL = RATE / 4 // Silent 250 ms after count-in; no extra beat.
        private const val COUNT_FALLBACK_DELAY = RATE * 120L / 1000L // Only without timestamps.
        private const val COUNT_EXTRA_DELAY = RATE * 50L / 1000L // Additional 50 ms score delay.
    }
    private val countSamples = (timing.countSeconds * RATE).roundToLong()
    private val scoreStartSamples = countSamples + (timing.bgmLeadSeconds * RATE).roundToLong()
    private val endSamples = (timing.endSeconds * RATE).roundToLong().coerceAtLeast(1L)
    private data class Clock(val samples: Long, val nanos: Long, val interpolate: Boolean = true)
    @Volatile private var clock: Clock? = null
    @Volatile private var running = false
    private var started = false

    /** Interpolate up to one input block for smooth animation, never run far ahead of capture. */
    fun elapsedSeconds(): Double {
        val c = clock ?: return 0.0
        val extra = if (c.interpolate) ((System.nanoTime() - c.nanos) / 1e9)
            .coerceIn(0.0, BLOCK.toDouble() / RATE) else 0.0
        return (c.samples.toDouble() / RATE + extra).coerceAtMost(endSamples.toDouble() / RATE)
    }

    fun start() {
        check(!started)
        started = true
        running = true
        Thread({ capture() }, "utamaru-staff-game").start()
    }

    fun stop() { running = false }

    @SuppressLint("MissingPermission")
    private fun capture() {
        var echo: TrainingEcho? = null
        var mic: AudioRecord? = null
        var countTrack: AudioTrack? = null
        var bgmPlayback: StaffGameBgmPlayback? = null
        var error: String? = null
        try {
            bgmPlayback = bgm?.let { StaffGameBgmPlayback(context, it, bgaSurface, onVideoFrame, onVideoSize, onVideoFallback, preparedVideo) }
            if (!running) return
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0) { "AudioRecord buffer: $minimum" }
            val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minimum, BLOCK * 2 * 8))
            mic = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord initialization failed" }
            val mediaStart = scoreStartSamples + 48L * (if (bgm?.audioFile != null)
                bgm.audioStartMs else bgm?.offsetMs ?: 0L)
            if (useEchoCanceler && bgm != null) {
                val filter = TrainingEcho()
                echo = filter
                val source = bgm.audioFile ?: bgm.file
                Thread({
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                        TrainingReference.stream(context, source, filter)
                    } catch (e: Exception) {
                        if (!filter.stopped && running) {
                            filter.stopped = true
                            onEchoUnavailable()
                        }
                    }
                }, "TrainingReference").start()
            }
            val detector = PitchDetector(downsampleFactor = 2, minHz = 30.0, maxHz = 2100.0,
                analysisRate = 24_000.0, minRms = staffGameMinRms(noiseThresholdPercent), yinThreshold = 0.20,
                yinFallbackThreshold = 0.30, analysisWindowSize = WINDOW, octaveCorrection = true, gameOctaveGuard = true)
            if (!running) return
            if (timing.countInBeats > 0) {
                // Use exactly the same synthesized click as the editor's 8-beat count-in.
                // For four beats, render only the first four; no changes to the editor synth.
                val synth = CountInClickSynth(bpm, RATE)
                // Keep the output stream alive beyond the count-in boundary so a
                // presentation timestamp can cross that boundary before playback stops.
                val clicks = ShortArray(countSamples.toInt() + COUNT_TAIL)
                synth.render(0, clicks, countSamples.toInt())
                val output = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(clicks.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                countTrack = output
                val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (bgm == null) manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { output.setPreferredDevice(it) }
                output.setVolume(0.7f)
                check(output.write(clicks, 0, clicks.size, AudioTrack.WRITE_BLOCKING) == clicks.size) {
                    "Count-in audio write failed"
                }
                check(output.state == AudioTrack.STATE_INITIALIZED) { "Count-in audio initialization failed" }
            }
            if (!running) return
            val pcm = ShortArray(BLOCK)
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord start failed" }
            // Prime the input window before the audible count begins.
            var warmup = WINDOW * 2
            while (running && warmup > 0) {
                val amount = record.read(pcm, 0, minOf(BLOCK, warmup), AudioRecord.READ_NON_BLOCKING)
                check(amount >= 0) { "AudioRecord warmup read: $amount" }
                if (amount == 0) { Thread.sleep(4L); continue }
                detector.push(pcm, amount)
                warmup -= amount
            }
            if (!running) return
            // No-count mode starts directly after input warmup; no silent click track or count delay.
            countTrack?.let { output ->
                // Follow audible presentation, not frames merely consumed by the mixer.
                // Keep draining the microphone, but never score the count-in.
                output.play()
                val deadline = System.nanoTime() + ((timing.countSeconds + 3.0) * 1e9).roundToLong()
                val timestamp = AudioTimestamp()
                var anchorFrame: Long? = null
                var anchorNs = 0L
                var lastQuery = 0L
                var played = 0L
                val countEnd = countSamples + COUNT_EXTRA_DELAY
                while (running && played < countEnd) {
                    val amount = record.read(pcm, 0, BLOCK, AudioRecord.READ_NON_BLOCKING)
                    check(amount >= 0) { "AudioRecord count-in read: $amount" }
                    if (amount > 0) detector.push(pcm, amount)
                    val head = (output.playbackHeadPosition.toLong() and 0xFFFF_FFFFL)
                        .coerceIn(0L, (countSamples + COUNT_TAIL))
                    val now = System.nanoTime()
                    if (lastQuery == 0L || now - lastQuery >= 100_000_000L) {
                        lastQuery = now
                        if ((try { output.getTimestamp(timestamp) } catch (_: Exception) { false }) &&
                            timestamp.framePosition in 1L..(countSamples + COUNT_TAIL) && timestamp.nanoTime > 0L &&
                            now - timestamp.nanoTime in -500_000_000L..500_000_000L) {
                            anchorFrame = timestamp.framePosition
                            anchorNs = timestamp.nanoTime
                        }
                    }
                    val presented = staffGameCountPresentedFrames(head, now, anchorFrame, anchorNs,
                        RATE, countEnd, COUNT_FALLBACK_DELAY)
                    if (presented > played) {
                        played = presented
                        // Do not extrapolate the count-in clock: that would move the
                        // timeline past the count-in before the audio boundary itself.
                        clock = Clock((played - COUNT_EXTRA_DELAY).coerceAtLeast(0L), now, interpolate = false)
                    }
                    check(now < deadline || played == countEnd) { "Count-in audio timed out" }
                    if (amount == 0) Thread.sleep(4L)
                }
            }
            if (!running) return
            // Start at the end of the count-in. For negative offsets, play BGM
            // from its head during the pre-roll and keep feeding the detector,
            // but do not judge pitch until the score's zero boundary.
            val match = StaffGameOctaveMatch(timing, scoreTargets, onPitch)
            val release = TrainingRelease(staffGameMinRms(noiseThresholdPercent))
            val attacks = StaffGameAttackFilter(match::accept)
            var samples = countSamples
            var nextPitch = if (samples < scoreStartSamples) scoreStartSamples else
                (samples / HOP + 1L) * HOP
            var previousPitch = scoreStartSamples
            clock = Clock(samples, System.nanoTime())
            // Keep the playback clock on raw input. Feed scoring and recording
            // with original frame positions, draining the overlap buffer at EOF.
            var input = samples
            var skip = if (echo == null) 0 else TrainingEcho.DELAY
            while (running && samples < endSamples) {
                val draining = input >= endSamples
                val raw = if (draining) {
                    val size = minOf(BLOCK.toLong(), endSamples - samples + skip).toInt()
                    pcm.fill(0, 0, size)
                    size
                } else {
                    bgmPlayback?.advance((input - scoreStartSamples).toDouble() / RATE)
                    record.read(pcm, 0, minOf(BLOCK.toLong(), endSamples - input).toInt(), AudioRecord.READ_NON_BLOCKING)
                }
                if (!running) break
                check(raw >= 0) { "AudioRecord read: $raw" }
                if (raw == 0) {
                    Thread.sleep(4L)
                    continue
                }
                echo?.process(pcm, raw, input - mediaStart)
                input += raw
                clock = Clock(minOf(input, endSamples), System.nanoTime())
                val drop = minOf(raw, skip)
                skip -= drop
                val amount = raw - drop
                if (amount == 0) continue
                if (drop > 0) pcm.copyInto(pcm, 0, drop, raw)
                var offset = 0
                while (offset < amount && running) {
                    val boundary = minOf(nextPitch, endSamples)
                    val take = minOf((amount - offset).toLong(), boundary - samples).toInt()
                    // nextPitch splits the pre-roll at slot zero. Reads end at endSamples.
                    if (samples >= scoreStartSamples) recording?.append(pcm, offset, take)
                    detector.push(pcm, take, offset)
                    if (samples >= scoreStartSamples) {
                        release.push(pcm, offset, take)
                        match.write(pcm, offset, take, samples)
                    }
                    offset += take
                    samples += take
                    if (samples == boundary) {
                        if (samples > scoreStartSamples) {
                            if (running) {
                                val from = previousPitch.toDouble() / RATE
                                val to = samples.toDouble() / RATE
                                val scored = staffGameFullyScored(timing, scoreTargets, from, to)
                                val hz = detector.detectForPlay().takeUnless { release.released }
                                if (running) attacks.push(from, to, hz, scored)
                            }
                        }
                        previousPitch = samples
                        // Resume the existing 40ms capture grid at score zero.
                        nextPitch = (samples / HOP + 1L) * HOP
                    }
                }
            }
            if (running) attacks.finish()
        } catch (e: Exception) {
            if (running) error = e.message ?: e.javaClass.simpleName
        } finally {
            running = false
            echo?.stopped = true
            recording?.finish()
            preparedVideo?.discard()
            bgmPlayback?.close()
            bgaSurface?.release()
            try { countTrack?.stop() } catch (_: Exception) {}
            try { countTrack?.release() } catch (_: Exception) {}
            try { mic?.stop() } catch (_: Exception) {}

            try { mic?.release() } catch (_: Exception) {}
            onDone(error)
        }
    }
}
