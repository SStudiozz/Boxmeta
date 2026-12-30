package com.google.ai.edge.gallery.ui.llmchat

import com.google.ai.edge.litertlm.ExecutorStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRtGenerationTest {
  @Test
  fun countsPlainAndSpeculativeTokens() {
    val stats = ExecutorStats(
      moduleName = "LLM",
      metrics = mapOf(
        "plain_steps" to 20.0,
        "mtp_emitted_tokens" to 4.0,
        "draft_verify_emitted_tokens" to 2.0,
      ),
    )
    assertEquals(26L, stats.generatedDecodeTokenCount())
  }

  @Test
  fun readsNestedLlmStatsWithoutDoubleCountingParent() {
    val stats = ExecutorStats(
      moduleName = "ENGINE",
      metrics = mapOf("unrelated_counter" to 100.0),
      substats = listOf(
        ExecutorStats(moduleName = "LLM", metrics = mapOf("plain_steps" to 37.0)),
      ),
    )
    assertEquals(37L, stats.generatedDecodeTokenCount())
  }

  @Test
  fun continuesOnlyWhenOutputLimitWasReached() {
    assertTrue(shouldContinueLiteRtAfterLimit("stop", 128L, 128))
    assertFalse(shouldContinueLiteRtAfterLimit("stop", 127L, 128))
    assertFalse(shouldContinueLiteRtAfterLimit("max_tokens", 128L, 128))
    assertFalse(shouldContinueLiteRtAfterLimit("cancelled", 128L, 128))
  }

  @Test
  fun handlesCumulativeCounterReset() {
    assertEquals(15L, generatedTokenDelta(15L, 100L))
    assertEquals(5L, generatedTokenDelta(205L, 200L))
  }
}
