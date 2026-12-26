package org.example.voicepitchlooper

/** One instance per stream. Power is normalized to full scale; 48 kHz input. */
internal class TrainingRelease(private val floorRms: Double = .006) {
    private val floorPower = floorRms * floorRms
    private var reference = 0.0
    private var previous = 0.0
    private var valley = 0.0
    private var remaining = 0
    private var count = 0
    private var sum = 0.0
    val released get() = remaining > 0

    fun push(pcm: ShortArray, offset: Int, length: Int) {
        for (i in offset until offset+length) {
            val sample = pcm[i].toDouble()
            sum += sample*sample
            if (++count == 960) {
                update(sum / (960.0*32768*32768), count)
                count = 0
                sum = 0.0
            }
        }
    }

    fun update(power: Double, step: Int): Boolean {
        if (remaining > 0) {
            // A rising voice can restart below the previous singer level.
            if (power >= floorPower && (power > valley*4.0 || power > reference*.16)) {
                remaining = 0
                reference = power
            } else {
                valley = minOf(valley, power)
                remaining = (remaining-step).coerceAtLeast(0)
                if (remaining == 0) reference = power
            }
        } else {
            // Require a sustained reference, not an isolated transient.
            reference = maxOf(reference*.94, minOf(previous, power))
            if (reference > 16*floorPower && power < reference*.083 && power < 12*floorPower) {
                remaining = 9600
                valley = power
            }
        }
        previous = power
        return released
    }
}
