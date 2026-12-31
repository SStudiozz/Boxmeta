package com.google.ai.edge.gallery.ui.common.chat

import com.google.ai.edge.gallery.common.processLlmResponse

/**
 * Converts escaped newline sequences incrementally instead of rescanning and replacing the
 * entire accumulated answer on every streaming update.
 */
internal class StreamingResponseBuffer {
  private val visible = StringBuilder()
  private var pendingBackslash = false

  @Synchronized
  fun append(rawDelta: String, final: Boolean = false): String {
    val combined = StringBuilder()
    if (pendingBackslash) combined.append('\\')
    combined.append(rawDelta)
    pendingBackslash = false

    val holdsBackslash = !final && combined.isNotEmpty() && combined.last() == '\\'
    val processedLength = if (holdsBackslash) combined.length - 1 else combined.length
    if (processedLength > 0) {
      visible.append(processLlmResponse(combined.substring(0, processedLength)))
    }
    if (holdsBackslash) pendingBackslash = true
    if (final && pendingBackslash) {
      visible.append('\\')
      pendingBackslash = false
    }
    return visible.toString()
  }
}
