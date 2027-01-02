package com.google.ai.edge.gallery.ui.llmchat

import android.content.Context
import android.util.Log
import com.chaquo.python.android.AndroidPlatform
import com.chaquo.python.Python
import org.json.JSONArray
import java.util.concurrent.CancellationException

/** Bridge to the bundled upstream Context Compression Engine. */
object CceCompactor {
  private const val TAG = "BoxCceCompactor"
  private val lock = Any()

  fun countTokens(context: Context, messagesJson: String, latestQuery: String = ""): Int =
    synchronized(lock) {
      if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
      val module = Python.getInstance().getModule("box_cce")
      module.callAttr("count_tokens_json", messagesJson, latestQuery).toString().toInt()
    }

  fun compact(
    context: Context,
    messagesJson: String,
    latestQuery: String,
    tokenThreshold: Int,
    force: Boolean = false,
  ): String =
    synchronized(lock) {
      try {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        // The interpreter and CCE's SQLite/index state are process-wide. Keep
        // initialization, engine calls and JSON validation inside one critical section.
        val module = Python.getInstance().getModule("box_cce")
        val result = module.callAttr(
          "compact_json",
          messagesJson,
          latestQuery,
          context.cacheDir.absolutePath,
          tokenThreshold.coerceAtLeast(512),
          force,
        ).toString()
        JSONArray(result)
        Log.i(TAG, "CCE compacted conversation history at threshold=$tokenThreshold tokens")
        result
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        // Compaction is an optimization, never a prerequisite for answering.
        Log.w(TAG, "CCE failed; preserving the original conversation history", error)
        messagesJson
      }
    }
}
