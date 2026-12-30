package com.google.ai.edge.gallery.runtime

import org.junit.Assert.assertTrue
import org.junit.Test

class MobileMoEChatPromptTest {
    @Test
    fun restoresChronologicalTurnsAndSavedSystemPrompt() {
        val history = """[
            {"role":"system","content":"Keep exact IDs."},
            {"role":"user","content":"Which build?"},
            {"role":"assistant","content":"ORCHID-47"},
            {"role":"tool","content":"Checked the build."}
        ]"""
        val prompt = MobileMoEChatPrompt.forSavedConversation(history, "Continue.")
        assertTrue(prompt.startsWith("<|begin_of_text|><|header_start|>system"))
        assertTrue(prompt.contains("Keep exact IDs."))
        assertTrue(prompt.indexOf("Which build?") < prompt.indexOf("ORCHID-47"))
        assertTrue(prompt.indexOf("ORCHID-47") < prompt.indexOf("Tool result: Checked the build."))
        assertTrue(prompt.endsWith("Continue.<|eot|><|header_start|>assistant<|header_end|>\n\n"))
    }

    @Test
    fun usesCurrentSystemPromptWhenTranscriptHasNoSystemMessage() {
        val prompt = MobileMoEChatPrompt.forSavedConversation(
            """[{"role":"user","content":"Hello"}]""",
            "Continue.",
            "Current system prompt.",
        )
        assertTrue(prompt.contains("Current system prompt."))
    }
}
