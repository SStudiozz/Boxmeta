package com.google.ai.edge.gallery.ui.render

import android.content.Context

enum class RenderResolutionPreset(val scale: Float, val label: String) {
  NATIVE(1f, "100%"),
  BALANCED(0.75f, "75%"),
  POTATO(0.5f, "50%"),
}

object RenderResolutionSettings {
  private const val PREFERENCES_NAME = "box_render_settings"
  private const val KEY_TINY_GARDEN_SCALE = "tiny_garden_scale"

  fun get(context: Context): RenderResolutionPreset {
    val savedScale = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
      .getFloat(KEY_TINY_GARDEN_SCALE, RenderResolutionPreset.NATIVE.scale)
    return RenderResolutionPreset.values().minBy { kotlin.math.abs(it.scale - savedScale) }
  }

  fun save(context: Context, preset: RenderResolutionPreset) {
    context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
      .edit()
      .putFloat(KEY_TINY_GARDEN_SCALE, preset.scale)
      .apply()
  }
}
