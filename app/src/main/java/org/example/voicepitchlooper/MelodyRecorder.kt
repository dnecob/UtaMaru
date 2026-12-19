package org.example.voicepitchlooper

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Simple beat-quantized, monophonic pitch capture for humming / whistling.
 * Optionally retains the same PCM in an editor cache while extracting one note per cell.
 * Input sample clock, not UI refreshes, determines each beat boundary.
 */
internal class MelodyRecorder(
    private val bpm: Double,
    private val maxBeats: Int,
    private val slotsPerCapture: Int = 4,
    private val onBeat: (Int, Int?) -> Unit,
    private val onDone: (String?) -> Unit,
    private val recordingPcm: EditorRecordingPcm? = null,
    private val outputDevice: android.media.AudioDeviceInfo? = null,
    private val startSlot: Int = 0
) {
    companion object {
        private const val RATE = 48_000
        private const val BLOCK = 960 // 20 ms, matches the main audio engine.
        private const val DOWNSAMPLE = 2
        private const val DEFAULT_WINDOW = 2048 // at 24 kHz (~85 ms)
    }

    @Volatile private var running = false
    @Volatile var progressedBeats = 0.0
        private set
    private var worker: Thread? = null
    @Volatile private var activeMetronome: RecordingMetronome? = null

    fun start() {
        check(worker == null) { "録音は既に開始されています" }
        require(bpm in ScoreParser.MIN_BPM.toDouble()..ScoreParser.MAX_BPM.toDouble() && maxBeats in 1..ScoreParser.MAX_BEATS && slotsPerCapture in listOf(1, 2, 4))
        running = true
        worker = Thread({ capture() }, "utamaru-melody-capture").apply { start() }
    }

    fun stop() { running = false; activeMetronome?.stop() }

    @SuppressLint("MissingPermission") // MainActivity requests RECORD_AUDIO before starting.
    private fun capture() {
        var microphone: AudioRecord? = null
        var metronome: RecordingMetronome? = null
        var error: String? = null
        val octaveReview = RecordingOctaveReview()
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val minimum = AudioRecord.getMinBufferSize(RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0) { "この端末では48kHzの録音ができません" }
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minimum, BLOCK * 2 * 8)
            )
            microphone = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "マイクを初期化できません" }
            val samplesPerBeat = RATE * 60.0 * slotsPerCapture / (bpm * ScoreParser.SLOTS_PER_QUARTER)
            // Use only the beginning of each grid cell. At the fastest grid
            // (200 BPM, sixteenths), shrink the window to 75 ms so it never
            // crosses the next cell. The detector receives an entire fresh
            // window for each cell; no PCM from the previous cell is used.
            val windowSize = minOf(DEFAULT_WINDOW, (samplesPerBeat / DOWNSAMPLE).toInt())
            val windowSamples = windowSize * DOWNSAMPLE
            val detector = PitchDetector(downsampleFactor = DOWNSAMPLE, minHz = 30.0,
                maxHz = 2000.0, analysisRate = 24_000.0,
                minRms = 0.001, yinThreshold = 0.20, yinFallbackThreshold = 0.30,
                analysisWindowSize = windowSize, octaveCorrection = true)
            var samplesCaptured = 0L
            var beat = 0
            val pcm = ShortArray(BLOCK)
            recordingPcm?.open()
            if (running && outputDevice != null) {
                metronome = RecordingMetronome(outputDevice, bpm, startSlot)
                activeMetronome = metronome
                if (running) metronome.prepare()
            }
            if (!running) return
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "マイク録音を開始できません"
            }
            if (running) metronome?.start()
            while (running && beat < maxBeats) {
                val amount = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (!running) break
                check(amount >= 0) { "マイク読み取りエラー: $amount" }
                if (amount == 0) continue
                var offset = 0
                while (offset < amount && beat < maxBeats) {
                    val cellStart = (beat * samplesPerBeat).roundToLong()
                    val cellEnd = ((beat + 1) * samplesPerBeat).roundToLong()
                    val windowEnd = cellStart + windowSamples
                    // Split AudioRecord blocks at exact sample-clock boundaries.
                    // Ignore the rest of the cell after its one pitch decision.
                    val segmentEnd = if (samplesCaptured < windowEnd) windowEnd else cellEnd
                    val take = minOf((amount - offset).toLong(), segmentEnd - samplesCaptured).toInt()
                    if (samplesCaptured < windowEnd) {
                        detector.push(pcm, take, offset)
                    }
                    samplesCaptured += take
                    offset += take
                    if (samplesCaptured == windowEnd) {
                        val hz = detector.detect()
                        val note = MelodyPitchQuantizer.noteFromHz(hz)
                        val prior = octaveReview.previousHz
                        val alternate = if (hz != null && prior != null && note != null)
                            detector.recordingOctaveAlternative(hz, prior) else null
                        octaveReview.add(beat, hz, note, MelodyPitchQuantizer.noteFromHz(alternate))
                        onBeat(beat, note)
                    }
                    if (samplesCaptured == cellEnd) beat++
                }
                recordingPcm?.append(pcm, offset)
                progressedBeats = (samplesCaptured / samplesPerBeat).coerceIn(0.0, maxBeats.toDouble())
            }
            // A cell is committed once its start window is complete. Stopping
            // before that leaves the unfinished cell untouched.
        } catch (e: Exception) {
            error = "録音エラー: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            running = false
            metronome?.stop()
            activeMetronome = null
            try { microphone?.stop() } catch (_: Exception) {}
            try { microphone?.release() } catch (_: Exception) {}
            try { recordingPcm?.finish() } catch (e: Exception) {
                if (error == null) error = "録音エラー: ${e.message ?: e.javaClass.simpleName}"
            }
            // All provisional cells have been posted. Only revise completed,
            // bracketed octave mistakes before the final UI callback.
            try {
                octaveReview.applyCorrections(onBeat)
            } finally {
                onDone(error)
            }
        }
    }
}

/** Pure Kotlin so this quantization step can be tested independently of Android. */
object MelodyPitchQuantizer {
    /** Returns MIDI note 24..95 (C1..B6), or null for an unvoiced cell. */
    fun noteFromHz(hz: Double?): Int? {
        if (hz == null || !hz.isFinite() || hz !in 30.0..2000.0) return null
        val note = 69.0 + 12.0 * log2(hz / 440.0)
        return if (note >= 23.5 && note < 95.5) note.roundToInt() else null
    }
}
