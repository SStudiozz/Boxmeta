package com.google.ai.edge.gallery.runtime

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes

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
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return emptyList()
        val rootPath = root.canonicalFile.toPath()
        return root.listFiles().orEmpty()
            .filter {
                it.isFile && !Files.isSymbolicLink(it.toPath()) && it.name.endsWith(".state")
            }
            .mapNotNull { state ->
                runCatching {
                    val canonical = state.canonicalFile.toPath()
                    if (!canonical.startsWith(rootPath)) return@runCatching null
                    val metadata = File(state.path + ".meta")
                    val metadataBytes = if (
                        metadata.isFile && !Files.isSymbolicLink(metadata.toPath())
                    ) metadata.length() else 0L
                    Entry(
                        key = state.name,
                        sizeBytes = state.length() + metadataBytes,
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
        val rootDir = directory(context)
        if (Files.isSymbolicLink(rootDir.toPath())) return false
        val root = rootDir.canonicalFile
        val target = File(root, key)
        if (Files.isSymbolicLink(target.toPath()) || !target.isFile) return false
        if (!target.canonicalFile.toPath().startsWith(root.toPath())) return false
        val metadata = File(target.path + ".meta")
        val temp = File(target.path + ".tmp")
        val metaTemp = File(metadata.path + ".tmp")
        return runCatching {
            val stateDeleted = Files.deleteIfExists(target.toPath())
            val metadataDeleted = Files.deleteIfExists(metadata.toPath()) || !Files.exists(metadata.toPath())
            val tempDeleted = Files.deleteIfExists(temp.toPath()) || !Files.exists(temp.toPath())
            val metaTempDeleted = Files.deleteIfExists(metaTemp.toPath()) || !Files.exists(metaTemp.toPath())
            stateDeleted && metadataDeleted && tempDeleted && metaTempDeleted
        }.getOrDefault(false)
    }

    fun clearAll(context: Context): Boolean {
        purgeLegacyCacheFiles(context)
        val root = directory(context)
        if (!Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        return deleteTreeWithoutFollowingLinks(root.toPath())
    }

    /** Remove cache files left by the previous AES-GCM staging implementation. */
    private fun purgeLegacyCacheFiles(context: Context) {
        val root = directory(context)
        if (!Files.isSymbolicLink(root.toPath())) {
            root.listFiles()?.filter {
                !Files.isSymbolicLink(it.toPath()) &&
                    (it.name.endsWith(".enc") || it.name.endsWith(".enc.tmp"))
            }?.forEach { runCatching { Files.deleteIfExists(it.toPath()) } }
        }
        deleteTreeWithoutFollowingLinks(File(context.cacheDir, "kv-cache-working").toPath())
    }

    /** Remove cache data without following symlinks. */
    private fun deleteTreeWithoutFollowingLinks(target: Path): Boolean {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return true
        return try {
            Files.walkFileTree(target, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: Path,
                    error: java.io.IOException?,
                ): FileVisitResult {
                    if (error != null) throw error
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
            true
        } catch (_: Exception) {
            false
        }
    }
}