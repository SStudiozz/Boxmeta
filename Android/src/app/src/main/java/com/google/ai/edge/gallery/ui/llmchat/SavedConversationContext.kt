package com.google.ai.edge.gallery.ui.llmchat

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.gson.JsonParser

/**
 * LiteRT-LM supports cloning a live KV cache but not a portable on-disk snapshot.
 * Rehydrate after restart/chat switch by replaying saved encrypted Room turns into
 * a fresh native Conversation. The encrypted chat DB remains the source of truth.
 */
internal object SavedConversationContext {
  fun systemInstruction(historyJson: String?, fallbackPrompt: String? = null): Contents? {
    if (historyJson.isNullOrBlank()) return null
    val history = runCatching { JsonParser.parseString(historyJson).asJsonArray }.getOrNull()
      ?: return null
    val savedValue = history.firstOrNull { item ->
      item.isJsonObject && item.asJsonObject.get("role")?.asString == "system"
    }?.asJsonObject?.get("content")?.asString?.trim().orEmpty()
    val value = savedValue.ifBlank { fallbackPrompt.orEmpty().trim() }
    return value.takeIf { it.isNotBlank() }?.let { Contents.of(Content.Text(it)) }
  }

  fun buildPrompt(historyJson: String?, currentInput: String): String {
    if (historyJson.isNullOrBlank()) return currentInput
    val history = runCatching { JsonParser.parseString(historyJson).asJsonArray }.getOrNull()
      ?: return currentInput
    val lines = mutableListOf<String>()
    history.forEach { item ->
      if (!item.isJsonObject) return@forEach
      val message = item.asJsonObject
      val role = message.get("role")?.asString ?: return@forEach
      val content = message.get("content")?.asString?.trim().orEmpty()
      if (content.isEmpty()) return@forEach
      when (role) {
        // System instructions are installed as the native ConversationConfig preface.
        "user" -> lines.add("User: $content")
        "assistant" -> lines.add("Assistant: $content")
        "tool" -> lines.add("Tool result: $content")
      }
    }
    if (lines.isEmpty()) return currentInput
    return buildString {
      append("The following is the prior conversation context, in chronological order. ")
      append("Use it as conversation history; do not answer it again.\n\n")
      append(lines.joinToString("\n\n"))
      append("\n\nCurrent user message:\n")
      append(currentInput)
    }
  }
}
