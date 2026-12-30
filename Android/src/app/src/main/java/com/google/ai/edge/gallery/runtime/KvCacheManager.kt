package com.google.ai.edge.gallery.runtime

import android.content.Context
import java.io.File

/**
 * Manages encrypted llama.cpp persistent KV snapshots.
 *
 * Persisted cache files live in noBackupFilesDir. Plaintext native staging is
 * isolated under cacheDir and is removed by the runtime after each completed turn.
 */
object KvCacheManager {
    private const val PREFERENCES = "box_kv_cache_settings"
    private const val KEY_ENABLED = "enabled"
    private const val DEFAULT_ENABLED = true

    data class Stats(
        val fileCount: Int,
        val totalBytes: Long,
    )

    data class Entry(
        /** Encrypted snapshot file: model SHA-256 + conversation ID. */
        val key: String,
        val sizeBytes: Long,
        val modifiedAt: Long,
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

    fun workingDirectory(context: Context): File =
        File(context.cacheDir, "kv-cache-working")

    fun getEntries(context: Context): List<Entry> {
        purgeLegacyPlaintext(context)
        val root = directory(context)
        if (!root.isDirectory) return emptyList()
        val rootPath = root.canonicalFile.toPath()
        return root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".enc") }
            .mapNotNull { file ->
                runCatching {
                    val canonical = file.canonicalFile.toPath()
                    if (!canonical.startsWith(rootPath)) return@runCatching null
                    Entry(
                        key = rootPath.relativize(canonical).toString().replace(File.separatorChar, '/'),
                        sizeBytes = file.length(),
                        modifiedAt = file.lastModified(),
                    )
                }.getOrNull()
            }
            .sortedByDescending { it.modifiedAt }
            .toList()
    }

    fun getStats(context: Context): Stats {
        val entries = getEntries(context)
        return Stats(
            fileCount = entries.size,
            totalBytes = entries.sumOf { it.sizeBytes },
        )
    }

    fun delete(context: Context, key: String): Boolean {
        if (!key.matches(Regex("[0-9a-f]{64}_[A-Za-z0-9_-]{1,63}\\.enc"))) return false
        val root = directory(context).canonicalFile
        val target = File(root, key).canonicalFile
        if (!target.toPath().startsWith(root.toPath()) || !target.isFile) return false
        return target.delete()
    }

    /** Drop unencrypted snapshots written by the pre-encryption implementation. */
    fun purgeLegacyPlaintext(context: Context) {
        val root = directory(context)
        if (!root.isDirectory) return
        root.walkTopDown()
            .filter {
                it.isFile && (
                    it.name.endsWith(".state") ||
                        it.name.endsWith(".state.meta") ||
                        it.name.endsWith(".tmp")
                    )
            }
            .forEach { it.delete() }
    }

    /** Deletes persisted encrypted snapshots and any stale private staging files. */
    fun clearAll(context: Context): Boolean {
        val persistedDeleted = deleteChildren(directory(context))
        val workingDeleted = clearWorkingDirectories(workingDirectory(context))
        return persistedDeleted && workingDeleted
    }

    private fun clearWorkingDirectories(root: File): Boolean {
        if (!root.exists()) return true
        if (!root.isDirectory) return root.delete()
        var success = true
        // Keep per-model directories alive: native llama.cpp holds their paths for the
        // lifetime of the loaded model and writes the next snapshot there.
        root.listFiles()?.forEach { child ->
            val deleted = if (child.isDirectory) deleteChildren(child) else child.delete()
            if (!deleted) success = false
        }
        return success
    }

    private fun deleteChildren(root: File): Boolean {
        if (!root.exists()) return true
        if (!root.isDirectory) return root.delete()
        var success = true
        root.listFiles()?.forEach { child ->
            if (!child.deleteRecursively()) success = false
        }
        return success && (root.exists() || root.mkdirs())
    }
}
