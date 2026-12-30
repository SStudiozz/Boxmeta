package com.google.ai.edge.gallery.runtime

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

/** MobileMoE-S/M/L chat template from the official Meta model card. */
internal object MobileMoEChatPrompt {
    fun forUserMessage(
        input: String,
        isFirstTurn: Boolean,
        systemInstruction: String = "",
    ): String {
        require(input.isNotBlank()) { "Message cannot be empty" }
        val beginningOfText = if (isFirstTurn) "<|begin_of_text|>" else "<|eot|>"
        val systemPrompt = if (isFirstTurn && systemInstruction.isNotBlank()) {
            "<|header_start|>system<|header_end|>\n\n$systemInstruction<|eot|>"
        } else {
            ""
        }
        return beginningOfText + systemPrompt +
            "<|header_start|>user<|header_end|>\n\n" +
            input +
            "<|eot|><|header_start|>assistant<|header_end|>\n\n"
    }

    /** Rebuild a saved PTE transcript without materializing a Gson JSON DOM. */
    fun forSavedConversation(
        historyJson: String,
        currentInput: String,
        systemInstruction: String = "",
    ): String {
        require(currentInput.isNotBlank()) { "Message cannot be empty" }
        val turns = StringBuilder(minOf(historyJson.length + 128, 1_048_576))
        var savedSystem = ""

        JsonReader(StringReader(historyJson)).use { reader ->
            reader.isLenient = true
            require(reader.peek() == JsonToken.BEGIN_ARRAY) {
                "Saved conversation history must be a JSON array"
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

                val text = content.orEmpty()
                if (role == "system") {
                    if (savedSystem.isBlank() && text.isNotBlank()) savedSystem = text
                    continue
                }
                if (text.isBlank()) continue
                val targetRole = when (role) {
                    "assistant" -> "assistant"
                    "user", "tool" -> "user"
                    else -> continue
                }
                val turnText = if (role == "tool") "Tool result: $text" else text
                turns.append("<|header_start|>").append(targetRole)
                    .append("<|header_end|>\n\n")
                    .append(turnText).append("<|eot|>")
            }
            reader.endArray()
        }

        val system = savedSystem.ifBlank { systemInstruction }
        val prompt = StringBuilder(
            minOf(historyJson.length + currentInput.length + system.length + 128, 1_048_576)
        ).append("<|begin_of_text|>")
        if (system.isNotBlank()) {
            prompt.append("<|header_start|>system<|header_end|>\n\n")
                .append(system).append("<|eot|>")
        }
        prompt.append(turns)
            .append("<|header_start|>user<|header_end|>\n\n")
            .append(currentInput)
            .append("<|eot|><|header_start|>assistant<|header_end|>\n\n")
        return prompt.toString()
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
