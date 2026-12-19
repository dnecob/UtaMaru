package org.example.voicepitchlooper

import java.io.BufferedOutputStream
import java.io.File
import kotlin.math.abs

/** Disk-backed recording. Only the compact 20 ms peaks are shared with the UI. */
internal class EditorRecordingPcm(val file: File) {
    private var stream: BufferedOutputStream? = null
    private val peaks = ArrayList<Float>()
    private val bytes = ByteArray(1920)
    private var partial = 0f
    @Volatile var frames = 0L
        private set

    fun open() { stream = BufferedOutputStream(file.outputStream(), 65536) }

    fun append(pcm: ShortArray, count: Int) {
        require(count in 0..minOf(pcm.size, bytes.size / 2))
        if (count == 0) return
        if (frames % 262144 < count) check(file.usableSpace > 8L * 1024 * 1024) { "Recording cache full" }
        for (i in 0 until count) {
            val v = pcm[i].toInt()
            bytes[i * 2] = v.toByte(); bytes[i * 2 + 1] = (v shr 8).toByte()
        }
        checkNotNull(stream).write(bytes, 0, count * 2)
        synchronized(peaks) {
            var at = frames
            for (i in 0 until count) {
                partial = maxOf(partial, abs(pcm[i].toInt() / 32768f))
                at++
                if (at % 960 == 0L) { peaks.add(partial); partial = 0f }
            }
            frames = at
        }
    }

    fun finish() { val output = stream; stream = null; output?.close() }
    fun peakCount(): Int = synchronized(peaks) { peaks.size + if (frames % 960L != 0L) 1 else 0 }
    fun peakBetween(from: Int, to: Int): Float = synchronized(peaks) {
        val size = peaks.size + if (frames % 960L != 0L) 1 else 0
        var peak = 0f
        for (i in from.coerceIn(0, size) until to.coerceIn(0, size)) {
            peak = maxOf(peak, if (i < peaks.size) peaks[i] else partial)
        }
        peak
    }
    fun allPeaks(): FloatArray = synchronized(peaks) {
        FloatArray(peaks.size + if (frames % 960L != 0L) 1 else 0) { i -> if (i < peaks.size) peaks[i] else partial }
    }
}
