package org.example.voicepitchlooper

import kotlin.math.roundToInt

/** Shared visual time scale for the score and BGM; does not alter playback timing. */
internal fun staffGamePixelsPerMs(slotPixels: Int, bpm: Double): Double = slotPixels * bpm / 15000.0

internal fun staffGameBgmLeadingPixels(offsetMs: Long, slotPixels: Int, bpm: Double): Int =
    if (offsetMs >= 0L) 0 else (-offsetMs.toDouble() * staffGamePixelsPerMs(slotPixels, bpm)).roundToInt()
