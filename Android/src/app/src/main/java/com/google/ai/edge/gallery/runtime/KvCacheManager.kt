package com.google.ai.edge.gallery.runtime

import android.content.Context
import java.io.File

/**
 * Manages on-device llama.cpp persistent KV snapshots.
 *
 * Cache files live in noBackupFilesDir because they are derived data and can be
 * regenerated. This manager deliberately does not touch the encrypted chat database.
 */
object KvCacheManager {
    private const val PREFERENCES = "box_kv_cache_settings"
    private const val KEY_ENABLED = "enabled"
    private const val DEFAULT_ENABLED = true

    data class Stats(
        val fileCount: Int,
        val totalBytes: Long,
    )

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun directory(context: Context): File =
        File(context.noBackupFilesDir, "kv-cache")

    fun getStats(context: Context): Stats {
        val root = directory(context)
        if (!root.isDirectory) return Stats(fileCount = 0, totalBytes = 0L)

        var count = 0
        var bytes = 0L
        root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".state") }
            .forEach {
                count += 1
                bytes += it.length()
            }
        return Stats(fileCount = count, totalBytes = bytes)
    }

    /**
     * Removes every persisted snapshot and metadata file, but leaves the cache
     * directory available for the native runtime to recreate future snapshots.
     */
    fun clearAll(context: Context): Boolean {
        val root = directory(context)
        if (!root.exists()) return true
        if (!root.isDirectory) return root.delete()

        var success = true
        root.listFiles()?.forEach { child ->
            if (!child.deleteRecursively()) success = false
        }
        return success && (root.exists() || root.mkdirs())
    }
}
