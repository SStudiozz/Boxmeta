package com.google.ai.edge.gallery.ui.llmchat

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.gson.JsonParser

/**
 * LiteRT-LM 0.21.0 supports native initialMessages and prefillPrefaceOnInit.
 * Recreate the saved message history inside a fresh native Conversation and prefill
 * its KV cache on creation. Encrypted Room/SQLCipher remains the source of truth.
 */
internal object SavedConversationContext {
  fun systemInstruction(historyJson: String?, fallbackPrompt: String? = null): Contents? {
    val history = if (historyJson.isNullOrBlank()) null else
      runCatching { JsonParser.parseString(historyJson).asJsonArray }.getOrNull()
    val savedValue = history?.firstOrNull { item ->
      item.isJsonObject && item.asJsonObject.get("role")?.asString == "system"
    }?.asJsonObject?.get("content")?.asString?.trim().orEmpty()
    val value = savedValue.ifBlank { fallbackPrompt.orEmpty().trim() }
    return value.takeIf { it.isNotBlank() }?.let { Contents.of(Content.Text(it)) }
  }

  /** Convert persisted turns to native role-tagged LiteRT-LM messages in chronological order. */
  fun initialMessages(historyJson: String?): List<Message> {
    if (historyJson.isNullOrBlank()) return emptyList()
    val history = runCatching { JsonParser.parseString(historyJson).asJsonArray }.getOrNull()
      ?: return emptyList()
    return buildList {
      history.forEach { item ->
        if (!item.isJsonObject) return@forEach
        val message = item.asJsonObject
        val role = message.get("role")?.asString ?: return@forEach
        val content = message.get("content")?.asString?.trim().orEmpty()
        if (content.isEmpty()) return@forEach
        when (role) {
          "user" -> add(Message.user(content))
          "assistant" -> add(Message.model(content))
          "tool" -> add(Message.user("Tool result: $content"))
        }
      }
    }
  }
}
