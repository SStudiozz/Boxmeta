package com.google.ai.edge.gallery.customtasks.agentchat

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Cleanup-only terminal policy while the workspace exceeds its 5 GiB budget.
 * Accept exactly one rm command with plain workspace paths; reject shell syntax,
 * pipelines, substitutions, globs, and any path that could escape /workspace.
 */
internal fun workspaceCleanupTargets(command: String): List<String>? {
  val trimmed = command.trim()
  if (trimmed.isEmpty() || trimmed.length > 4096) return null
  if (trimmed.any { it in "|&;$><(){}[]" } ||
    trimmed.contains('\'') || trimmed.contains('"') ||
    trimmed.contains(96.toChar()) || trimmed.contains('\\') ||
    trimmed.any { it == '\n' || it == '\r' || it == '\u0000' }
  ) return null

  val tokens = trimmed.split(Regex("\\s+"))
  if (tokens.firstOrNull() != "rm" || tokens.size < 2) return null
  val allowedFlags = setOf("-r", "-f", "-rf", "-fr")
  var afterEndOfOptions = false
  val targets = mutableListOf<String>()
  for (token in tokens.drop(1)) {
    if (token == "--" && !afterEndOfOptions) {
      afterEndOfOptions = true
      continue
    }
    if (!afterEndOfOptions && token in allowedFlags) continue
    if (token.startsWith("-") || !Regex("[A-Za-z0-9_./-]+").matches(token)) return null
    if (token.split('/').any { it == ".." }) return null

    val path = runCatching { Paths.get(token) }.getOrNull() ?: return null
    val normalized = path.normalize()
    if (path.isAbsolute) {
      val workspaceRoot = Paths.get("/workspace")
      if (!normalized.startsWith(workspaceRoot) || normalized == workspaceRoot) return null
      targets += workspaceRoot.relativize(normalized).toString()
    } else {
      if (normalized.toString().isBlank() || normalized.toString() == "." ||
        normalized.startsWith("..")
      ) return null
      targets += normalized.toString()
    }
  }
  return targets.takeIf { it.isNotEmpty() }
}

internal fun isAllowedWorkspaceCleanupCommand(command: String): Boolean =
  workspaceCleanupTargets(command) != null

/** Reject symlink components and canonical paths that would escape the app-private mirror. */
internal fun isSafeWorkspaceCleanupTarget(workspaceRoot: Path, relativeTarget: String): Boolean {
  val root = runCatching { workspaceRoot.toFile().canonicalFile.toPath() }.getOrNull() ?: return false
  val relative = runCatching { Paths.get(relativeTarget) }.getOrNull() ?: return false
  if (relative.isAbsolute || relative.toString().isBlank() ||
    relative.toString() == "." || relative.startsWith("..") ||
    relative.any { it.toString() == ".." }
  ) return false

  var current = root
  for (part in relative) {
    current = current.resolve(part)
    if (Files.isSymbolicLink(current)) return false
    if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
      val canonical = runCatching { current.toFile().canonicalFile.toPath() }.getOrNull() ?: return false
      if (!canonical.startsWith(root)) return false
    } else {
      break
    }
  }
  return true
}
