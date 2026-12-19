package org.example.voicepitchlooper

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow

/** Off-audio-thread registration and range calculation. No effect on manual settings. */
internal object AutoPitchRange {
    const val RATE = 48_000
    const val HOP = 960 // 20 ms
    const val LOWER_MARGIN_SEMITONES = 6.0
    const val UPPER_MARGIN_SEMITONES = 2.0
    const val MIN_VALID_WINDOWS = 20
    private val lowerMargin = 2.0.pow(LOWER_MARGIN_SEMITONES / 12.0)
    private val upperMargin = 2.0.pow(UPPER_MARGIN_SEMITONES / 12.0)

    fun registeredHz(pcm: ShortArray): Double? {
        require(pcm.size == RATE)
        val detector = PitchDetector(downsampleFactor = 2, minHz = 30.0, maxHz = 2100.0,
            analysisRate = 24_000.0, minRms = 0.006, yinThreshold = 0.20,
            yinFallbackThreshold = 0.30, analysisWindowSize = 2048, octaveCorrection = true)
        val frequencies = ArrayList<Double>()
        for (offset in pcm.indices step HOP) {
            detector.push(pcm, minOf(HOP, pcm.size - offset), offset)
            detector.detect()?.takeIf { it.isFinite() && it > 0.0 }?.let { frequencies.add(it) }
        }
        if (frequencies.size < MIN_VALID_WINDOWS) return null
        frequencies.sort()
        val middle = frequencies.size / 2
        return if (frequencies.size % 2 == 0)
            (frequencies[middle - 1] + frequencies[middle]) / 2.0 else frequencies[middle]
    }

    /** Unclamped upper bound, including the same margin as calculate(). */
    fun requiredUpper(voiceHz: Double, highHz: Double): Double = highHz / voiceHz * upperMargin

    /** Smallest whole-octave reduction that fits, or the largest allowed reduction. */
    fun suggestedDownOctaves(voiceHz: Double, highHz: Double, maxDown: Int): Int {
        require(maxDown >= 0)
        var down = 0
        while (down < maxDown && requiredUpper(voiceHz, highHz / 2.0.pow(down)) > 15.0) down++
        return down
    }

    /** Minimal allowed reduction for each over-limit pitched part. Never shift other parts. */
    fun suggestedMidiPartDown(voiceHz: Double, bounds: List<MidiPartPitchBounds>,
                              octaveShift: Int): Map<Int, Int> = bounds.mapNotNull { part ->
        val maxDown = minOf((octaveShift + 2).coerceAtLeast(0), (part.lowPitch / 12).coerceAtLeast(0))
        val down = suggestedDownOctaves(voiceHz, part.highHz, maxDown)
        if (down > 0) part.part.id to down else null
    }.toMap()

    fun loweredHz(hz: Double, octaves: Int): Double = hz / 2.0.pow(octaves)

    // Temporary playback copies only. Preserve rests, timing, and the percussion plan.
    fun lowerScore(notes: List<ScoreNote>, octaves: Int): List<ScoreNote> =
        if (octaves == 0) notes else notes.map { note ->
            val hz = note.frequency
            if (hz == null) note else {
                val octave = note.label.last().digitToInt() - octaves
                require(octave in 1..6)
                note.copy(label = note.label.dropLast(1) + octave, frequency = loweredHz(hz, octaves))
            }
        }

    fun lowerMidi(plan: MidiPlaybackPlan, octaves: Int): MidiPlaybackPlan =
        if (octaves == 0) plan else MidiPlaybackPlan(
            plan.notes.map { note ->
                val pitch = note.pitch - 12 * octaves
                require(pitch in 0..127)
                note.copy(pitch = pitch)
            }, plan.edges, plan.lengthSamples, plan.peakVoices, plan.partCount,
            plan.boostedParts, plan.boostDb, plan.percussion)

    fun calculate(voiceHz: Double, lowHz: Double, highHz: Double): PitchRange {
        require(voiceHz.isFinite() && voiceHz > 0 && lowHz.isFinite() && lowHz > 0 &&
            highHz.isFinite() && highHz >= lowHz)
        // Round outwards to the existing slider steps, always retaining unity.
        val low = (floor(lowHz / voiceHz / lowerMargin * 20.0) / 20.0).coerceIn(0.1, 1.0)
        val high = (ceil(requiredUpper(voiceHz, highHz) * 4.0) / 4.0).coerceIn(1.0, 15.0)
        return PitchRange(low, high)
    }
}
