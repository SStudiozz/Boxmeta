package com.google.ai.edge.gallery.runtime

import java.io.File

/** CPU topology defaults for heterogeneous Android processors. */
object CpuThreadDefaults {
    private const val MAX_INFERENCE_THREADS = 8

    private fun availableThreads(): Int =
        Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_INFERENCE_THREADS)

    /** Prefer high-frequency cores for autoregressive token decoding. */
    fun performanceThreads(): Int {
        val count = availableThreads()
        val frequencies = (0 until count).mapNotNull { cpu ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq")
                    .readText().trim().toLongOrNull()
            }.getOrNull()?.takeIf { it > 0L }
        }
        val maximum = frequencies.maxOrNull() ?: return minOf(4, count)
        val fastCores = frequencies.count { it >= maximum * 0.9 }
        return fastCores.coerceIn(1, minOf(4, count))
    }

    /** Prompt prefill is compute-heavy and can use all available CPU workers. */
    fun batchThreads(): Int = availableThreads()
}