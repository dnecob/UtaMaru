package org.example.voicepitchlooper

/**
 * Ordinary staff PSOLA output with the same single-voice DSP as MidiPitchBank.
 * The staff score clock and rest selection stay in AudioEngine. Unlike the
 * MIDI event renderer, a staff slot does not retrigger a note attack.
 */
internal class StaffPitchRenderer(
    maxRatio: Double,
    minRatio: Double,
    enableShortGapLegato: Boolean
) {
    private val shifter = PitchShifter(maxRatio, minRatio,
        enableShortGapLegato = enableShortGapLegato, inverseMidiGrains = true)
    private val wet = DoubleArray(960)
    private val dry = DoubleArray(960)
    private val wetFilter = ScoreHighPass(48000.0)
    private val dryFilter = ScoreHighPass(48000.0)
    private val gainEnvelope = OutputGainEnvelope()
    private val highPitchGain = HighPitchGainProcessor(gainEnvelope, midiAutoGainCurve = true)

    /** Reuses its output buffer, in PCM sample units, without clipping. */
    fun render(input: ShortArray, length: Int, targetRatio: Double, inputHz: Double?,
               targetHz: Double?, legatoAllowed: Boolean, upcomingInputRms: Double,
               highPassPercent: Int): DoubleArray {
        require(length in 0..wet.size && length <= input.size)
        shifter.process(input, length, targetRatio, mute = targetHz == null,
            inputFundamentalHz = inputHz, suppressRawFallback = true,
            reuseChordOutput = true, shareChordDryFallback = true,
            legatoAllowed = legatoAllowed, upcomingInputRms = upcomingInputRms,
            chordOutput = wet)
        // As in MIDI, compensate only the pitched component, not consonants,
        // and keep the two filter histories independent.
        val ratio = if (targetHz != null && inputHz != null && inputHz > 0.0)
            targetRatio else null
        if ((ratio != null && ratio > 1.0) || gainEnvelope.needsRelease()) {
            highPitchGain.process(wet, length, ratio)
        }
        for (i in 0 until length) {
            dry[i] = shifter.chordDryFallback[i] * 32767.0
        }
        // The PSOLA target is selected in the synthesis/output domain.
        // Follow that target as MIDI does, rather than delaying it a second time.
        if (highPassPercent > 0 || wetFilter.needsFadeOut()) {
            wetFilter.process(wet, length, targetHz, highPassPercent)
        }
        if (highPassPercent > 0 || dryFilter.needsFadeOut()) {
            dryFilter.process(dry, length, targetHz, highPassPercent)
        }
        for (i in 0 until length) wet[i] += dry[i]
        return wet
    }
}
