package com.google.ai.edge.gallery.runtime

import android.content.Context

/**
 * App-wide defaults for imported GGUF models. Changes apply the next time a model is initialized.
 * A context size of 0 keeps the model's GGUF metadata/default context length.
 */
data class GgufRuntimeSettings(
    val contextSize: Int = 0,
    val gpuLayers: Int = 99,
    val cpuThreads: Int = CpuThreadDefaults.performanceThreads(),
    val cpuThreadsBatch: Int = CpuThreadDefaults.batchThreads(),
    val maxBatchSize: Int = 256,
    val useMmap: Boolean = true,
    val useMlock: Boolean = false,
    val useQ8KvCache: Boolean = false,
)

object GgufRuntimeSettingsStore {
    private const val PREFS_NAME = "gguf_runtime_settings"
    private const val KEY_CONTEXT_SIZE = "context_size"
    private const val KEY_GPU_LAYERS = "gpu_layers"
    private const val KEY_CPU_THREADS = "cpu_threads"
    private const val KEY_CPU_THREADS_BATCH = "cpu_threads_batch"
    private const val KEY_MAX_BATCH_SIZE = "max_batch_size"
    private const val KEY_USE_MMAP = "use_mmap"
    private const val KEY_USE_MLOCK = "use_mlock"
    private const val KEY_USE_Q8_KV_CACHE = "use_q8_kv_cache"

    fun read(context: Context): GgufRuntimeSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return GgufRuntimeSettings(
            contextSize = prefs.getInt(KEY_CONTEXT_SIZE, 0).coerceIn(0, 8192),
            gpuLayers = prefs.getInt(KEY_GPU_LAYERS, 99).coerceIn(0, 99),
            cpuThreads = prefs.getInt(
                KEY_CPU_THREADS, CpuThreadDefaults.performanceThreads()
            ).coerceIn(1, 8),
            cpuThreadsBatch = prefs.getInt(
                KEY_CPU_THREADS_BATCH, CpuThreadDefaults.batchThreads()
            ).coerceIn(1, 8),
            maxBatchSize = prefs.getInt(KEY_MAX_BATCH_SIZE, 256).coerceIn(32, 4096),
            useMmap = prefs.getBoolean(KEY_USE_MMAP, true),
            useMlock = prefs.getBoolean(KEY_USE_MLOCK, false),
            useQ8KvCache = prefs.getBoolean(KEY_USE_Q8_KV_CACHE, false),
        )
    }

    fun save(context: Context, settings: GgufRuntimeSettings) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_CONTEXT_SIZE, settings.contextSize.coerceIn(0, 8192))
            .putInt(KEY_GPU_LAYERS, settings.gpuLayers.coerceIn(0, 99))
            .putInt(KEY_CPU_THREADS, settings.cpuThreads.coerceIn(1, 8))
            .putInt(KEY_CPU_THREADS_BATCH, settings.cpuThreadsBatch.coerceIn(1, 8))
            .putInt(KEY_MAX_BATCH_SIZE, settings.maxBatchSize.coerceIn(32, 4096))
            .putBoolean(KEY_USE_MMAP, settings.useMmap)
            .putBoolean(KEY_USE_MLOCK, settings.useMlock)
            .putBoolean(KEY_USE_Q8_KV_CACHE, settings.useQ8KvCache)
            .apply()
    }
}
