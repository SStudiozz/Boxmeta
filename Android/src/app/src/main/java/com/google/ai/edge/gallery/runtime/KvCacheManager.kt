package com.google.ai.edge.gallery.runtime

import android.content.Context
import java.io.File

/** Manages direct, app-private llama.cpp KV snapshots. */
object KvCacheManager {
    private const val PREFERENCES = "box_kv_cache_settings"
    private const val KEY_ENABLED = "enabled"
    private const val DEFAULT_ENABLED = true

    data class Stats(val fileCount: Int, val totalBytes: Long)
    data class Entry(val key: String, val sizeBytes: Long, val modifiedAt: Long)

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun directory(context: Context): File = File(context.noBackupFilesDir, "kv-cache")

    fun getEntries(context: Context): List<Entry> {
        purgeLegacyCacheFiles(context)
        val root = directory(context)
        if (!root.isDirectory) return emptyList()
        val rootPath = root.canonicalFile.toPath()
        return root.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".state") }
            .mapNotNull { state ->
                runCatching {
                    val canonical = state.canonicalFile.toPath()
                    if (!canonical.startsWith(rootPath)) return@runCatching null
                    val metadata = File(state.path + ".meta")
                    Entry(
                        key = state.name,
                        sizeBytes = state.length() + (if (metadata.isFile) metadata.length() else 0L),
                        modifiedAt = state.lastModified(),
                    )
                }.getOrNull()
            }
            .sortedByDescending { it.modifiedAt }
    }

    fun getStats(context: Context): Stats {
        val entries = getEntries(context)
        return Stats(entries.size, entries.sumOf { it.sizeBytes })
    }

    fun delete(context: Context, key: String): Boolean {
        if (!key.matches(Regex("[0-9a-f]{64}_[A-Za-z0-9_-]{1,63}\\.state"))) return false
        val root = directory(context).canonicalFile
        val target = File(root, key).canonicalFile
        if (!target.toPath().startsWith(root.toPath()) || !target.isFile) return false
        val metadata = File(target.path + ".meta")
        val temp = File(target.path + ".tmp")
        val metaTemp = File(metadata.path + ".tmp")
        val stateDeleted = target.delete()
        val metadataDeleted = !metadata.exists() || metadata.delete()
        temp.delete()
        metaTemp.delete()
        return stateDeleted && metadataDeleted
    }

    fun clearAll(context: Context): Boolean {
        purgeLegacyCacheFiles(context)
        val root = directory(context)
        if (!root.exists()) return true
        var success = true
        root.listFiles()?.forEach { if (!it.deleteRecursively()) success = false }
        return success
    }

    /** Remove cache files left by the previous AES-GCM staging implementation. */
    private fun purgeLegacyCacheFiles(context: Context) {
        val root = directory(context)
        root.listFiles()?.filter {
            it.name.endsWith(".enc") || it.name.endsWith(".enc.tmp")
        }?.forEach { it.delete() }
        File(context.cacheDir, "kv-cache-working").deleteRecursively()
    }
}