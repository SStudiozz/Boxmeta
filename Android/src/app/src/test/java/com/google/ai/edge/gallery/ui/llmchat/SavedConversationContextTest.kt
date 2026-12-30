package com.google.ai.edge.gallery.ui.llmchat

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
      {"role":"tool","tool_call_id":"call-1","content":"Checked"},
      {"role":"user","content":"What platform?"}
    ]"""
    val restored = SavedConversationContext.restore(history)
    assertEquals(
      listOf(Role.USER, Role.MODEL, Role.USER, Role.USER),
      restored.initialMessages.map { it.role },
    )
    assertEquals(4, restored.initialMessages.size)
    assertEquals("Preserve exact identifiers.", restored.systemPromptText)
  }

  @Test
  fun usesCurrentSystemPromptWhenHistoryHasNoSystemInstruction() {
    val restored = SavedConversationContext.restore(
      """[{"role":"user","content":"Hello"}]""",
      "Keep answers compact.",
    )
    assertEquals("Keep answers compact.", restored.systemPromptText)
    assertEquals(1, restored.initialMessages.size)
  }

  @Test
  fun emptyOrInvalidHistoryProducesAnEmptyPreface() {
    assertTrue(SavedConversationContext.restore("[]").initialMessages.isEmpty())
    assertTrue(SavedConversationContext.restore("not-json").initialMessages.isEmpty())
    assertEquals(
      "Keep answers compact.",
      SavedConversationContext.restore(null, "Keep answers compact.").systemPromptText,
    )
  }
}
