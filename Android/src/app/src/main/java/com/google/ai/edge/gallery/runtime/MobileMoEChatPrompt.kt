package com.google.ai.edge.gallery.runtime

import com.google.gson.JsonParser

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

    /** Rebuild a saved PTE transcript as one correctly templated prompt. */
    fun forSavedConversation(
        historyJson: String,
        currentInput: String,
        systemInstruction: String = "",
    ): String {
        require(currentInput.isNotBlank()) { "Message cannot be empty" }
        val messages = JsonParser.parseString(historyJson).asJsonArray
        val savedSystem = messages.firstOrNull { item ->
            item.isJsonObject && item.asJsonObject.get("role")?.asString == "system"
        }?.asJsonObject?.get("content")?.asString.orEmpty()
        val system = savedSystem.ifBlank { systemInstruction }
        val prompt = StringBuilder("<|begin_of_text|>")
        if (system.isNotBlank()) {
            prompt.append("<|header_start|>system<|header_end|>\n\n")
                .append(system).append("<|eot|>")
        }
        messages.forEach { item ->
            if (!item.isJsonObject) return@forEach
            val message = item.asJsonObject
            val role = message.get("role")?.asString ?: return@forEach
            val content = message.get("content")?.asString.orEmpty()
            if (role == "system" || content.isBlank()) return@forEach
            val targetRole = when (role) {
                "assistant" -> "assistant"
                "user", "tool" -> "user"
                else -> return@forEach
            }
            val text = if (role == "tool") "Tool result: $content" else content
            prompt.append("<|header_start|>").append(targetRole).append("<|header_end|>\n\n")
                .append(text).append("<|eot|>")
        }
        prompt.append("<|header_start|>user<|header_end|>\n\n")
            .append(currentInput)
            .append("<|eot|><|header_start|>assistant<|header_end|>\n\n")
        return prompt.toString()
    }
}
