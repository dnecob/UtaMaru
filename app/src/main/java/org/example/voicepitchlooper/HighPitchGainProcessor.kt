package org.example.voicepitchlooper

import kotlin.math.abs
import kotlin.math.pow

/**
 * Upward-pitch loudness compensation, independent of manual output boost.
 * For finite ratios above 1x, the ratio minus one is the target gain in dB:
 * 2x -> +1 dB, 4x -> +3 dB, 15x and above -> +14 dB.
 * Ratios at or below 1x (or invalid ratios) receive no automatic boost.
 * Normal and MIDI voices share the same curve and existing gain envelope.
 */
internal class HighPitchGainProcessor(
    private val envelope: OutputGainEnvelope = OutputGainEnvelope(),
    private val midiAutoGainCurve: Boolean = false
) {
    companion object {
        fun autoGain(pitchRatio: Double?): Double {
            val ratio = pitchRatio?.takeIf { it.isFinite() && it > 1.0 }
                ?.coerceAtMost(15.0) ?: return 1.0
            return 10.0.pow((ratio - 1.0) / 20.0)
        }

        // Keep the MIDI entry point compatible; both paths use one formula.
        fun midiAutoGain(pitchRatio: Double?): Double = autoGain(pitchRatio)
    }

    private fun requestedAutoGain(pitchRatio: Double?): Double =
        if (midiAutoGainCurve) midiAutoGain(pitchRatio) else autoGain(pitchRatio)

    fun process(samples: ShortArray, count: Int, pitchRatio: Double?) {
        envelope.apply(samples, count, 1.0, requestedAutoGain(pitchRatio))
    }

    fun process(samples: DoubleArray, count: Int, pitchRatio: Double?) {
        envelope.apply(samples, count, 1.0, requestedAutoGain(pitchRatio))
    }
}

/**
 * Shared smooth gain envelope for the high-pitch and manual paths.
 * No adaptive peak limiting. Retains 16-bit saturation to prevent integer wraparound.
 * Both entrypoints share state, so toggling the boost does not reset the gain.
 */
internal class OutputGainEnvelope {
    companion object {
        private const val MANUAL_RELEASE_PER_FRAME = 0.12
        private const val AUTO_ATTACK_PER_FRAME = 0.50
        private const val AUTO_RELEASE_PER_FRAME = 0.60
    }

    private var appliedGain = 1.0
    private var autoReleaseFrames = 0

    /** A short ramp after leaving an active gain is required to avoid clicks. */
    fun needsRelease(): Boolean = appliedGain != 1.0

    fun apply(samples: ShortArray, count: Int, manualGain: Double, autoGain: Double) {
        require(count in 0..samples.size)
        applyGain(count, manualGain, autoGain) { i, gain ->
            samples[i] = (samples[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    fun apply(samples: DoubleArray, count: Int, manualGain: Double, autoGain: Double) {
        require(count in 0..samples.size)
        applyGain(count, manualGain, autoGain) { i, gain -> samples[i] *= gain }
    }

    private inline fun applyGain(count: Int, manualGain: Double, autoGain: Double,
                                 scale: (Int, Double) -> Unit) {
        if (count == 0) return
        val requestedGain = manualGain * autoGain
        if (requestedGain == 1.0 && appliedGain == 1.0) return

        if (autoGain > 1.0) autoReleaseFrames = 6
        else if (autoReleaseFrames > 0) autoReleaseFrames--
        val firstGain = appliedGain
        val fraction = if (autoReleaseFrames > 0) {
            if (requestedGain >= firstGain) AUTO_ATTACK_PER_FRAME else AUTO_RELEASE_PER_FRAME
        } else MANUAL_RELEASE_PER_FRAME
        val lastGain = firstGain + (requestedGain - firstGain) * fraction
        val step = (lastGain - firstGain) / count
        var gain = firstGain
        for (i in 0 until count) {
            gain += step
            scale(i, gain)
        }
        appliedGain = if (requestedGain == 1.0 && abs(lastGain - 1.0) < 0.0005)
            1.0 else lastGain
    }
}
