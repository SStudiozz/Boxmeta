package com.google.ai.edge.gallery.customtasks.agentchat

import android.content.Context
import android.webkit.MimeTypeMap
import java.io.File
import java.nio.file.Paths

internal data class AgentWorkspaceArtifact(
  val relativePath: String,
  val fileName: String,
  val extension: String,
  val mimeType: String,
  val sizeBytes: Long,
  val description: String,
)

internal fun describeWorkspaceArtifact(
  context: Context,
  requestedPath: String,
  description: String,
): AgentWorkspaceArtifact {
  val raw = requestedPath.trim().replace('\\', '/')
  val relativeText = when {
    raw.startsWith("/workspace/") -> raw.removePrefix("/workspace/")
    else -> raw.removePrefix("./")
  }
  val normalized = Paths.get(relativeText).normalize()
  require(!normalized.isAbsolute && normalized.toString().isNotBlank() &&
    !normalized.startsWith("..")) {
    "Use a file path inside /workspace."
  }
  val file = LinuxSandboxManager.workspaceArtifactFile(context, normalized.toString())
  val extension = file.extension.lowercase()
  val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: when (extension) {
    "svg" -> "image/svg+xml"
    "md", "markdown" -> "text/markdown"
    "json" -> "application/json"
    "csv" -> "text/csv"
    "log", "txt" -> "text/plain"
    "html", "htm" -> "text/html"
    "yaml", "yml" -> "text/yaml"
    else -> "application/octet-stream"
  }
  return AgentWorkspaceArtifact(
    relativePath = normalized.toString().replace(File.separatorChar, '/'),
    fileName = file.name,
    extension = extension,
    mimeType = mimeType,
    sizeBytes = file.length(),
    description = description.trim().take(180),
  )
}
