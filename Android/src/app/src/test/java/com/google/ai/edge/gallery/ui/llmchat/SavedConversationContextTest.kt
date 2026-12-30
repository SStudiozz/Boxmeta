package com.google.ai.edge.gallery.ui.llmchat

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedConversationContextTest {
  @Test
  fun restoresSavedTurnsAsNativeUserAndModelMessagesInOrder() {
    val history = """[
      {"role":"system","content":"Preserve exact identifiers."},
      {"role":"user","content":"Which build?"},
      {"role":"assistant","content":"ORCHID-47"},
      {"role":"user","content":"What platform?"}
    ]"""
    val restored = SavedConversationContext.initialMessages(history)
    assertEquals(listOf(Role.USER, Role.MODEL, Role.USER), restored.map { it.role })
    assertEquals(
      listOf("Which build?", "ORCHID-47", "What platform?"),
      restored.map { it.toString() },
    )
    assertEquals(
      "Preserve exact identifiers.",
      SavedConversationContext.systemInstruction(history)
        ?.contents?.filterIsInstance<Content.Text>()?.first()?.text,
    )
  }

  @Test
  fun usesCurrentSystemPromptWhenHistoryHasNoSystemInstruction() {
    val history = """[{"role":"user","content":"Hello"}]"""
    assertEquals(
      "Keep answers compact.",
      SavedConversationContext.systemInstruction(history, "Keep answers compact.")
        ?.contents?.filterIsInstance<Content.Text>()?.first()?.text,
    )
  }

  @Test
  fun emptyOrInvalidHistoryProducesAnEmptyPreface() {
    assertTrue(SavedConversationContext.initialMessages("[]").isEmpty())
    assertTrue(SavedConversationContext.initialMessages("not-json").isEmpty())
    assertEquals(
      "Keep answers compact.",
      SavedConversationContext.systemInstruction(null, "Keep answers compact.")
        ?.contents?.filterIsInstance<Content.Text>()?.first()?.text,
    )
  }
}
