package com.google.ai.edge.gallery.ui.llmchat

import android.content.Context
import android.util.Log
import com.chaquo.python.AndroidPlatform
import com.chaquo.python.Python
import org.json.JSONArray

/** Bridge to the bundled upstream Context Compression Engine. */
object CceCompactor {
  private const val TAG = "BoxCceCompactor"
    private val lock = Any()

  private fun python(context: Context): Python = synchronized(lock) {
    if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
    Python.getInstance()
  }

  fun compact(context: Context, messagesJson: String, latestQuery: String, tokenThreshold: Int): String {
    val module = python(context).getModule("box_cce")
    val result = module.callAttr(
      "compact_json",
      messagesJson,
      latestQuery,
      context.cacheDir.absolutePath,
      tokenThreshold.coerceIn(512, 32768),
    ).toString()
    JSONArray(result)
    Log.i(TAG, "CCE compacted conversation history at threshold=$tokenThreshold tokens")
    return result
  }
}
