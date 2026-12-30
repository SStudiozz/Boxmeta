package com.google.ai.edge.gallery.ui.llmchat

import android.content.Context
import android.util.Log
import com.box.gallery.GalleryApplication
import com.chaquo.python.AndroidPlatform
import com.chaquo.python.Python
import org.json.JSONArray

/** Bridge to the bundled upstream Context Compression Engine. */
object CceCompactor {
  private const val TAG = "BoxCceCompactor"
  private const val CONTEXT_BUDGET = 2048
  private val lock = Any()

  private fun python(context: Context): Python = synchronized(lock) {
    if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
    Python.getInstance()
  }

  fun compact(context: Context, messagesJson: String, latestQuery: String): String {
    val module = python(context).getModule("box_cce")
    val result = module.callAttr(
      "compact_json",
      messagesJson,
      latestQuery,
      context.cacheDir.absolutePath,
      CONTEXT_BUDGET,
    ).toString()
    JSONArray(result)
    Log.i(TAG, "CCE compacted the GGUF conversation prompt")
    return result
  }
}
