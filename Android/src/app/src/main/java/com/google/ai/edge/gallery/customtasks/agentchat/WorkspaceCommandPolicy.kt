package com.google.ai.edge.gallery.customtasks.agentchat

import java.nio.file.Paths

/**
 * Cleanup-only terminal policy while the workspace exceeds its 5 GiB budget.
 * Accept exactly one rm command with plain workspace paths; reject shell syntax,
 * pipelines, substitutions, globs, and any path that could escape /workspace.
 */
internal fun isAllowedWorkspaceCleanupCommand(command: String): Boolean {
  val trimmed = command.trim()
  if (trimmed.isEmpty() || trimmed.length > 4096) return false
  if (trimmed.any { it in "|&;\`$><(){}[]" } ||
    trimmed.contains('\'') || trimmed.contains('"') || trimmed.contains('\\') ||
    trimmed.any { it == '\n' || it == '\r' || it == '\u0000' }
  ) return false

  val tokens = trimmed.split(Regex("\\s+"))
  if (tokens.firstOrNull() != "rm" || tokens.size < 2) return false
  val allowedFlags = setOf("-r", "-f", "-rf", "-fr")
  var afterEndOfOptions = false
  var hasTarget = false
  for (token in tokens.drop(1)) {
    if (token == "--" && !afterEndOfOptions) {
      afterEndOfOptions = true
      continue
    }
    if (!afterEndOfOptions && token in allowedFlags) continue
    if (token.startsWith("-") || !Regex("[A-Za-z0-9_./-]+").matches(token)) return false
    if (token.split('/').any { it == ".." }) return false

    val path = runCatching { Paths.get(token) }.getOrNull() ?: return false
    val normalized = path.normalize()
    if (path.isAbsolute) {
      val workspaceRoot = Paths.get("/workspace")
      if (!normalized.startsWith(workspaceRoot) || normalized == workspaceRoot) return false
    } else if (normalized.toString().isBlank() ||
      normalized.toString() == "." || normalized.startsWith("..")
    ) return false
    hasTarget = true
  }
  return hasTarget
}
