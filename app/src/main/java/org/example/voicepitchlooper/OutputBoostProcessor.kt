package org.example.voicepitchlooper

import kotlin.math.pow

/**
 * Manual output boost (+3..+18dB), combined with existing upward-pitch
 * compensation using one shared gain envelope. The audio loop does not call
 * this class at 0dB. The HighPitchGainProcessor owns that independent path.
 */
internal class OutputBoostProcessor(
    private val envelope: OutputGainEnvelope = OutputGainEnvelope()
) {
    companion object {
        const val MAX_BOOST_DB = 18
        const val STEP_DB = 3
    }

    fun process(samples: ShortArray, count: Int, boostDb: Int, pitchRatio: Double? = null) {
        require(boostDb in 1..MAX_BOOST_DB)
        // No manual gain computation is performed when boost is 0 dB;
        // the caller branches to HighPitchGainProcessor instead.
        val manualGain = 10.0.pow(boostDb / 20.0)
        envelope.apply(samples, count, manualGain, HighPitchGainProcessor.autoGain(pitchRatio))
    }

    fun process(samples: DoubleArray, count: Int, boostDb: Int, pitchRatio: Double? = null) {
        require(boostDb in 1..MAX_BOOST_DB)
        val manualGain = 10.0.pow(boostDb / 20.0)
        envelope.apply(samples, count, manualGain, HighPitchGainProcessor.autoGain(pitchRatio))
    }
}
