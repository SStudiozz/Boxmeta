package com.google.ai.edge.gallery.ui.llmchat

import com.google.ai.edge.litertlm.Content
import org.junit.Assert.assertEquals
import org.junit.Test

class SavedConversationContextTest {
  @Test
  fun restoresPriorTurnsAndAppendsCurrentInput() {
    val history = """[
      {"role":"system","content":"Preserve exact identifiers."},
      {"role":"user","content":"Which build?"},
      {"role":"assistant","content":"ORCHID-47"}
    ]"""
    assertEquals(
      "The following is the prior conversation context, in chronological order. " +
        "Use it as conversation history; do not answer it again.\n\n" +
        "User: Which build?\n\nAssistant: ORCHID-47" +
        "\n\nCurrent user message:\nContinue.",
      SavedConversationContext.buildPrompt(history, "Continue."),
    )
    assertEquals(
      "Preserve exact identifiers.",
      SavedConversationContext.systemInstruction(history)
        ?.contents?.filterIsInstance<Content.Text>()?.first()?.text,
    )
  }

  @Test
  fun usesCurrentSystemPromptWhenSavedTranscriptHasNoSystemEntry() {
    val history = """[{"role":"user","content":"Hello"}]"""
    assertEquals(
      "Keep answers compact.",
      SavedConversationContext.systemInstruction(history, "Keep answers compact.")
        ?.contents?.filterIsInstance<Content.Text>()?.first()?.text,
    )
  }

  @Test
  fun emptyOrInvalidHistoryLeavesCurrentInputUnchanged() {
    assertEquals("Hello", SavedConversationContext.buildPrompt("[]", "Hello"))
    assertEquals("Hello", SavedConversationContext.buildPrompt("not-json", "Hello"))
  }
}
