package com.google.ai.edge.gallery.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class MobileMoEChatPromptTest {
    @Test
    fun firstTurnAddsBeginningOfTextAndAssistantHeader() {
        assertEquals(
            "<|begin_of_text|><|header_start|>user<|header_end|>\n\nHello<|eot|><|header_start|>assistant<|header_end|>\n\n",
            MobileMoEChatPrompt.forUserMessage("Hello", isFirstTurn = true),
        )
    }

    @Test
    fun laterTurnDoesNotRepeatBeginningOfText() {
        assertEquals(
            "<|eot|><|header_start|>user<|header_end|>\n\nFollow-up<|eot|><|header_start|>assistant<|header_end|>\n\n",
            MobileMoEChatPrompt.forUserMessage("Follow-up", isFirstTurn = false),
        )
    }

    @Test
    fun systemInstructionIsAddedOnlyToFirstTurn() {
        val prompt = MobileMoEChatPrompt.forUserMessage(
            "Hello", isFirstTurn = true, systemInstruction = "Be concise"
        )
        assertEquals(
            "<|begin_of_text|><|header_start|>system<|header_end|>\n\nBe concise<|eot|>" +
                "<|header_start|>user<|header_end|>\n\nHello<|eot|>" +
                "<|header_start|>assistant<|header_end|>\n\n",
            prompt,
        )
    }

    @Test
    fun followUpDoesNotRepeatSystemInstruction() {
        val prompt = MobileMoEChatPrompt.forUserMessage(
            "Follow-up", isFirstTurn = false, systemInstruction = "Be concise"
        )
        assertEquals(
            "<|eot|><|header_start|>user<|header_end|>\n\nFollow-up<|eot|>" +
                "<|header_start|>assistant<|header_end|>\n\n",
            prompt,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankUserMessages() {
        MobileMoEChatPrompt.forUserMessage("  ", isFirstTurn = true)
    }

    @Test
    fun savedConversationRebuildsSystemAndPriorTurnsBeforeCurrentTurn() {
        val history = """[
          {"role":"system","content":"Keep exact facts."},
          {"role":"user","content":"What is the build tag?"},
          {"role":"assistant","content":"The build tag is ORCHID-47."}
        ]"""
        assertEquals(
            "<|begin_of_text|><|header_start|>system<|header_end|>\n\nKeep exact facts.<|eot|>" +
                "<|header_start|>user<|header_end|>\n\nWhat is the build tag?<|eot|>" +
                "<|header_start|>assistant<|header_end|>\n\nThe build tag is ORCHID-47.<|eot|>" +
                "<|header_start|>user<|header_end|>\n\nContinue.<|eot|>" +
                "<|header_start|>assistant<|header_end|>\n\n",
            MobileMoEChatPrompt.forSavedConversation(history, "Continue."),
        )
    }
}
