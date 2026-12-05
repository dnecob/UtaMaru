package org.example.voicepitchlooper

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One-shot diagnostic PCM tap at AudioRecord.read(), BEFORE every audio processor.
 * No disk writes occur on the high-priority microphone or audio DSP threads.
 * Captures at most six seconds of mono 48kHz signed 16-bit PCM per microphone start.
 */
internal class RawMicStartupCapture(
    context: Context,
    private val rate: Int,
    seconds: Int
) {
    companion object { private const val TAG = "UtaMaruRawMic" }

    private val outputFolder: File =
        context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
    private val samples = ShortArray(rate * seconds)
    private var used = 0
    private var completed = false

    init {
        Log.i(TAG, "capturing AudioRecord raw mono PCM16 ${rate}Hz for up to ${seconds}s; " +
            "folder=${outputFolder.absolutePath}")
    }

    @Synchronized
    fun appendFrame(frame: ShortArray) {
        if (completed) return
        val toCopy = minOf(frame.size, samples.size - used)
        if (toCopy > 0) {
            System.arraycopy(frame, 0, samples, used, toCopy)
            used += toCopy
        }
        if (used >= samples.size) finishLocked()
    }

    @Synchronized
    fun finish() = finishLocked()

    /** Called under the monitor. Ownership of [samples] is passed to a writer. */
    private fun finishLocked() {
        if (completed) return
        completed = true
        val sampleCount = used
        if (sampleCount == 0) {
            Log.i(TAG, "no PCM samples captured; no WAV file")
            return
        }
        val pcm = samples
        val dir = outputFolder
        Thread({
            try {
                if (!dir.isDirectory && !dir.mkdirs()) error("cannot create ${dir.absolutePath}")
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                val file = File(dir, "utamaru_raw_mic_${timestamp}.wav")
                saveWav(file, pcm, sampleCount, rate)
                Log.i(TAG, "SAVED path=${file.absolutePath} durationMs=${sampleCount * 1000L / rate}" +
                    " bytes=${file.length()} source=AudioRecord_before_processing")
            } catch (e: Exception) {
                Log.e(TAG, "WAV save failed", e)
            }
        }, "UtaMaruRawMicWavWriter").start()
    }

    private fun saveWav(file: File, pcm: ShortArray, sampleCount: Int, sampleRate: Int) {
        BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { out ->
            val dataBytes = sampleCount * 2
            fun u16(v: Int) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
            }
            fun u32(v: Int) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
                out.write((v ushr 16) and 0xFF)
                out.write((v ushr 24) and 0xFF)
            }
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            u32(36 + dataBytes)
            out.write("WAVE".toByteArray(Charsets.US_ASCII))
            out.write("fmt ".toByteArray(Charsets.US_ASCII))
            u32(16)
            u16(1) // PCM
            u16(1) // mono
            u32(sampleRate)
            u32(sampleRate * 2)
            u16(2) // bytes per frame
            u16(16) // bits per sample
            out.write("data".toByteArray(Charsets.US_ASCII))
            u32(dataBytes)
            val chunk = ByteArray(8192)
            var i = 0
            while (i < sampleCount) {
                val n = minOf(chunk.size / 2, sampleCount - i)
                for (j in 0 until n) {
                    val v = pcm[i + j].toInt()
                    chunk[j * 2] = v.toByte()
                    chunk[j * 2 + 1] = (v ushr 8).toByte()
                }
                out.write(chunk, 0, n * 2)
                i += n
            }
        }
    }
}
