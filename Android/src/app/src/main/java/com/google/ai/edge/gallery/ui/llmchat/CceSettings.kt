package com.google.ai.edge.gallery.ui.llmchat

import android.content.Context

/** User-selected token threshold for automatic CCE conversation compaction. */
object CceSettings {
  private const val PREFS = "box_cce_settings"
  private const val KEY_THRESHOLD = "token_threshold"
  const val DEFAULT_THRESHOLD = 4096
  private const val MIN_THRESHOLD = 512

  fun getTokenThreshold(context: Context, maxTokens: Int? = null): Int {
    val stored = context.applicationContext
      .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .getInt(KEY_THRESHOLD, DEFAULT_THRESHOLD)
      .coerceAtLeast(MIN_THRESHOLD)
    return if (maxTokens != null && maxTokens > 0) {
      stored.coerceIn(minOf(MIN_THRESHOLD, maxTokens), maxTokens)
    } else {
      stored
    }
  }

  fun setTokenThreshold(context: Context, threshold: Int, maxTokens: Int? = null) {
    val bounded = if (maxTokens != null && maxTokens > 0) {
      threshold.coerceIn(minOf(MIN_THRESHOLD, maxTokens), maxTokens)
    } else {
      threshold.coerceAtLeast(MIN_THRESHOLD)
    }
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .edit().putInt(KEY_THRESHOLD, bounded).apply()
  }
}
