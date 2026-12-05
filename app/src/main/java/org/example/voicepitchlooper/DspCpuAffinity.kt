package org.example.voicepitchlooper

import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File

/** Request affinity once, on the DSP worker itself, after
 * microphone-thread creation. Every start creates a fresh worker; AUTO never
 * calls sched_setaffinity. */
internal object DspCpuAffinity {
    enum class Mode { AUTO, BIG }
    private const val TAG = "UtaMaruPerf"
    private data class Topology(val little: IntArray, val big: IntArray, val source: String)
    private val loaded by lazy { System.loadLibrary("utamaru_cpu_affinity") }
    private external fun nativeApply(cpus: IntArray): String

    private fun readLong(file: File): Long? = try {
        file.readText().trim().toLongOrNull()?.takeIf { it > 0 }
    } catch (_: Exception) { null }

    internal fun splitByMetric(metrics: Map<Int, Long>): Pair<IntArray, IntArray>? {
        val minimum = metrics.values.minOrNull() ?: return null
        if (metrics.size < 2 || minimum <= 0 || metrics.values.all { it == minimum }) return null
        return metrics.filterValues { it == minimum }.keys.sorted().toIntArray() to
            metrics.filterValues { it > minimum }.keys.sorted().toIntArray()
    }

    private fun topology(): Topology? {
        val root = File("/sys/devices/system/cpu")
        val dirs = root.listFiles()?.mapNotNull { f ->
            val id = f.name.takeIf { it.matches(Regex("cpu[0-9]+")) }
                ?.removePrefix("cpu")?.toIntOrNull()
            id?.let { it to f }
        }?.toMap().orEmpty()
        for (metric in listOf("cpu_capacity", "cpufreq/cpuinfo_max_freq")) {
            val values = dirs.mapNotNull { (id, dir) -> readLong(File(dir, metric))?.let { id to it } }.toMap()
            if (values.size == dirs.size) splitByMetric(values)?.let { (little, big) ->
                return Topology(little, big, metric)
            }
        }
        // Explicit fallback ONLY for the two tested eight-core devices, whose
        // cluster indices are known. Do not guess on other models.
        if (dirs.isNotEmpty() && dirs.keys != (0..7).toSet()) return null
        return when (Build.MODEL) {
            "A003SH" -> Topology((0..5).toList().toIntArray(), intArrayOf(6, 7), "known_A003SH")
            "SH-M29" -> Topology((0..3).toList().toIntArray(), (4..7).toList().toIntArray(), "known_SH-M29")
            else -> null
        }
    }

    fun applyToCurrentThread(mode: Mode) {
        val tid = Process.myTid()
        if (mode == Mode.AUTO) {
            Log.i(TAG, "AFFINITY_START mode=AUTO tid=$tid action=unchanged")
            return
        }
        try {
            val topology = topology()
            if (topology == null) {
                Log.i(TAG, "AFFINITY_START mode=$mode tid=$tid action=fallback reason=unknown_topology")
                return
            }
            val cpus = topology.big
            loaded
            val result = nativeApply(cpus)
            Log.i(TAG, "AFFINITY_START mode=$mode tid=$tid source=${topology.source}" +
                " little=${topology.little.joinToString(",")} big=${topology.big.joinToString(",")}" +
                " requested=${cpus.joinToString(",")} $result")
        } catch (e: Exception) {
            Log.w(TAG, "AFFINITY_START mode=$mode tid=$tid action=fallback reason=${e.javaClass.simpleName}")
        } catch (e: LinkageError) {
            Log.w(TAG, "AFFINITY_START mode=$mode tid=$tid action=fallback reason=${e.javaClass.simpleName}")
        }
    }
}
