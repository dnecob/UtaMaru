package org.example.voicepitchlooper

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.pow

/**
 * Upward-pitch loudness compensation, deliberately independent of manual
 * output boost. 1x -> 0 dB, 2x -> +3.01 dB, 4x -> +6.02 dB.
 * Above 4x, increase gain linearly with pitch ratio (8x -> +12.04 dB,
 * 10x -> +13.98 dB, 15x -> +17.50 dB) to compensate further high-pitch loudness loss.
 * MIDI voices use a convex 1.5-power dB curve reaching +10 dB at 15x.
 * This is the ONLY gain path invoked by the audio loop at 0 dB manual boost.
 */
internal class HighPitchGainProcessor(
    private val envelope: OutputGainEnvelope = OutputGainEnvelope(),
    private val midiAutoGainCurve: Boolean = false
) {
    companion object {
        fun autoGain(pitchRatio: Double?): Double {
            val highRatio = pitchRatio?.takeIf { it.isFinite() && it > 1.0 }
                ?.coerceAtMost(15.0) ?: 1.0
            // Preserve the established curve through +2 octaves.
            // Continuous at 4x; keep the existing gain envelope.
            return if (highRatio <= 4.0) sqrt(highRatio) else highRatio * 0.5
        }

        // 0 dB at 1x, increasing convexly to +10 dB at 15x. The dB fraction is t^1.5, not the linear gain.
        fun midiAutoGain(pitchRatio: Double?): Double {
            val ratio = pitchRatio?.takeIf { it.isFinite() && it > 1.0 }
                ?.coerceAtMost(15.0) ?: 1.0
            val t = (ratio - 1.0) / 14.0
            return 10.0.pow(0.5 * t * sqrt(t))
        }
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
