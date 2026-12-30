package com.google.ai.edge.gallery.ui.llmchat

import com.google.ai.edge.litertlm.ExecutorStats

private const val PLAIN_STEPS = "plain_steps"
private const val MTP_EMITTED_TOKENS = "mtp_emitted_tokens"
private const val DRAFT_VERIFY_EMITTED_TOKENS = "draft_verify_emitted_tokens"

/** Returns cumulative sampled decode tokens from LiteRT's LLM executor counters. */
internal fun ExecutorStats.generatedDecodeTokenCount(): Long {
  val ownCount = listOf(PLAIN_STEPS, MTP_EMITTED_TOKENS, DRAFT_VERIFY_EMITTED_TOKENS)
    .sumOf { metric ->
      val value = metrics[metric] ?: 0.0
      if (value.isFinite() && value > 0.0) value.toLong() else 0L
    }
  if (ownCount > 0L || moduleName.equals("LLM", ignoreCase = true)) return ownCount
  return substats.sumOf { it.generatedDecodeTokenCount() }
}

/** Only the per-message output cap is continuable; context-window exhaustion is final. */
internal fun shouldContinueLiteRtAfterLimit(
  finishReason: String,
  generatedTokens: Long,
  maxOutputTokens: Int,
): Boolean =
  finishReason == "stop" && maxOutputTokens > 0 && generatedTokens >= maxOutputTokens.toLong()

/** Handles a runtime stats reset without producing a negative per-turn token count. */
internal fun generatedTokenDelta(current: Long, previous: Long): Long =
  if (current >= previous) current - previous else current
