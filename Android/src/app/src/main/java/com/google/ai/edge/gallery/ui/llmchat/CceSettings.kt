package com.google.ai.edge.gallery.ui.llmchat

import android.content.Context

/** User-selected token threshold for automatic CCE conversation compaction. */
object CceSettings {
  private const val PREFS = "box_cce_settings"
  private const val KEY_THRESHOLD = "token_threshold"
  const val DEFAULT_THRESHOLD = 4096
  private const val MIN_THRESHOLD = 512
  val THRESHOLD_OPTIONS = listOf(512, 1024, 2048, 4096, 6144, 8192, 12288, 16384, 32768)

  fun getTokenThreshold(context: Context, maxTokens: Int? = null): Int =
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .getInt(KEY_THRESHOLD, DEFAULT_THRESHOLD).coerceAtLeast(MIN_THRESHOLD)

  fun setTokenThreshold(context: Context, threshold: Int, maxTokens: Int? = null) {
    val bounded = threshold.coerceAtLeast(MIN_THRESHOLD)
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .edit().putInt(KEY_THRESHOLD, bounded).apply()
  }
}
