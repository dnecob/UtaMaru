package org.example.voicepitchlooper

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.util.Log
import java.io.File
import java.util.Locale

/** Best-effort Linux sampling. All file reads and formatting run off the DSP thread.
 * CPU is the worker's LAST scheduled CPU, not a time-weighted residency measurement.
 * Frequency is a sampled cpufreq policy value, not the worker's actual cycle rate.
 */
internal class DspCpuProbe private constructor(
    private val context: Context, private val tid: Int, private val config: String
) {
    private val thread = Thread({ sampleLoop() }, "UtaMaruCpuProbe").apply { isDaemon = true }

    companion object {
        private const val TAG = "UtaMaruPerf"
        fun start(context: Context, tid: Int, config: String): DspCpuProbe? = try {
            DspCpuProbe(context.applicationContext, tid, config).also { it.thread.start() }
        } catch (e: Exception) {
            Log.w(TAG, "CPU_PROBE start unavailable: ${e.javaClass.simpleName}")
            null
        }

        // proc stat field 2 is parenthesized and can contain spaces/parentheses.
        // After the closing parenthesis the first field is 3 (state); 39 is index 36.
        internal fun parseLastCpu(stat: String): Int? {
            val end = stat.lastIndexOf(')')
            if (end < 0) return null
            return stat.substring(end + 1).trim().split(Regex("\\s+"))
                .getOrNull(36)?.toIntOrNull()?.takeIf { it >= 0 }
        }
    }

    fun close() { thread.interrupt() }

    private fun read(path: String): String? = try {
        File(path).readText().trim()
    } catch (_: Exception) { null }

    private data class CoreSample(var count: Int = 0, var freqCount: Int = 0,
        var minKhz: Long = Long.MAX_VALUE, var maxKhz: Long = 0, var sumKhz: Long = 0) {
        fun add(khz: Long?) {
            count++
            if (khz == null || khz <= 0) return
            freqCount++; sumKhz += khz
            minKhz = minOf(minKhz, khz); maxKhz = maxOf(maxKhz, khz)
        }
        fun describe(cpu: Int): String = "cpu$cpu:n=$count,freq_n=$freqCount," +
            if (freqCount == 0) "MHz=NA" else String.format(Locale.US, "MHz[min/avg/max]=%.0f/%.0f/%.0f",
                minKhz / 1000.0, sumKhz.toDouble() / freqCount / 1000.0, maxKhz / 1000.0)
    }

    private fun sampleLoop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Exception) { }
        try {
            val path = "/proc/self/task/$tid"
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val debug = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            fun allowed(): String = read("$path/status")?.lineSequence()
                ?.firstOrNull { it.startsWith("Cpus_allowed_list:") }?.substringAfter(':')?.trim() ?: "NA"
            fun thermal(): String = try { pm?.currentThermalStatus?.toString() ?: "NA" }
                catch (_: Exception) { "NA" }
            fun nice(): String = try { Process.getThreadPriority(tid).toString() }
                catch (_: Exception) { "NA" }
            Log.i(TAG, "CPU_PROBE_START diag=1 model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT}" +
                " abi=${Build.SUPPORTED_ABIS.joinToString(",")} debugBuild=$debug debugger=${Debug.isDebuggerConnected()}" +
                " tid=$tid nice=${nice()} allowed=${allowed()} thermal=${thermal()} $config")
            val samples = sortedMapOf<Int, CoreSample>()
            var attempted = 0
            var begin = System.nanoTime()
            while (!Thread.currentThread().isInterrupted) {
                // Non-harmonic with 20ms DSP frames to reduce systematic phase bias.
                Thread.sleep(137L)
                attempted++
                val cpu = read("$path/stat")?.let { parseLastCpu(it) }
                if (cpu != null) {
                    val khz = read("/sys/devices/system/cpu/cpu$cpu/cpufreq/scaling_cur_freq")?.toLongOrNull()
                    samples.getOrPut(cpu) { CoreSample() }.add(khz)
                }
                val now = System.nanoTime()
                if (now - begin >= 5_000_000_000L) {
                    Log.i(TAG, "CPU_PROBE tid=$tid last_cpu_samples=${samples.values.sumOf { it.count }}/$attempted" +
                        " nice=${nice()} allowed=${allowed()} thermal=${thermal()}" +
                        " ${if (samples.isEmpty()) "cores=NA" else samples.entries.joinToString("; ") { it.value.describe(it.key) }}")
                    samples.clear(); attempted = 0; begin = now
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown. Never join/block the audio worker.
        } catch (e: Exception) {
            Log.w(TAG, "CPU_PROBE unavailable: ${e.javaClass.simpleName}")
        }
    }
}
