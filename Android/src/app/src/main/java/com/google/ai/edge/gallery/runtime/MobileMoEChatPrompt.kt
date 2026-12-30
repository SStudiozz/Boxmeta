package com.google.ai.edge.gallery.runtime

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
}
