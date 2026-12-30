package com.google.ai.edge.gallery.ui.llmchat

import android.content.Context

/** User-selected token threshold for automatic CCE conversation compaction. */
object CceSettings {
  private const val PREFS = "box_cce_settings"
  private const val KEY_THRESHOLD = "token_threshold"
  const val DEFAULT_THRESHOLD = 4096
  val OPTIONS = listOf(1024, 2048, 4096, 8192, 16384)

  fun getTokenThreshold(context: Context): Int =
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .getInt(KEY_THRESHOLD, DEFAULT_THRESHOLD)
      .coerceIn(512, 32768)

  fun setTokenThreshold(context: Context, threshold: Int) {
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .edit().putInt(KEY_THRESHOLD, threshold.coerceIn(512, 32768)).apply()
  }
}
