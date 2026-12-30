package com.google.ai.edge.gallery.ui.llmchat

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

internal data class RestoredConversation(
  val systemInstruction: Contents?,
  val initialMessages: List<Message>,
  val systemPromptText: String,
)

/**
 * LiteRT-LM 0.21.0 restores native role-tagged messages and prefills their KV context.
 * Stream the encrypted transcript JSON directly; do not materialize a second Gson DOM.
 */
internal object SavedConversationContext {
  fun restore(historyJson: String?, fallbackPrompt: String? = null): RestoredConversation {
    var savedSystemPrompt = ""
    val messages = mutableListOf<Message>()

    if (!historyJson.isNullOrBlank()) {
      runCatching {
        JsonReader(StringReader(historyJson)).use { reader ->
          reader.isLenient = true
          if (reader.peek() != JsonToken.BEGIN_ARRAY) {
            throw IllegalArgumentException("Saved conversation history must be a JSON array.")
          }
          reader.beginArray()
          while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
              reader.skipValue()
              continue
            }
            reader.beginObject()
            var role: String? = null
            var content: String? = null
            while (reader.hasNext()) {
              when (reader.nextName()) {
                "role" -> role = readString(reader)
                "content" -> content = readString(reader)
                else -> reader.skipValue()
              }
            }
            reader.endObject()

            val text = content?.trim().orEmpty()
            when (role) {
              "system" -> if (savedSystemPrompt.isBlank() && text.isNotBlank()) {
                savedSystemPrompt = text
              }
              "user" -> if (text.isNotBlank()) messages.add(Message.user(text))
              "assistant" -> if (text.isNotBlank()) messages.add(Message.model(text))
              "tool" -> if (text.isNotBlank()) messages.add(Message.user("Tool result: $text"))
            }
          }
          reader.endArray()
        }
      }.onFailure {
        savedSystemPrompt = ""
        messages.clear()
      }
    }

    val prompt = savedSystemPrompt.ifBlank { fallbackPrompt.orEmpty().trim() }
    val instruction = prompt.takeIf { it.isNotBlank() }?.let {
      Contents.of(Content.Text(it))
    }
    return RestoredConversation(instruction, messages, prompt)
  }

  private fun readString(reader: JsonReader): String? {
    return when (reader.peek()) {
      JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
      JsonToken.NULL -> {
        reader.nextNull()
        null
      }
      else -> {
        reader.skipValue()
        null
      }
    }
  }
}
