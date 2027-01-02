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

  fun compact(context: Context, messagesJson: String, latestQuery: String, tokenThreshold: Int): String {
    val budget = tokenThreshold.coerceAtLeast(512)
    // Avoid starting Chaquopy and loading CCE for ordinary short chats. UTF-8
    // bytes are a conservative upper bound on text-token count; reserve extra
    // room for per-message chat-template tokens. If the bound does not fit,
    // fall through to the real tokenizer and preserve the existing behavior.
    val messageCount = runCatching { JSONArray(messagesJson).length() }.getOrNull()
    if (messageCount != null && canSkipCompaction(
        historyUtf8Bytes = messagesJson.toByteArray(Charsets.UTF_8).size.toLong(),
        queryUtf8Bytes = latestQuery.toByteArray(Charsets.UTF_8).size.toLong(),
        messageCount = messageCount,
        budget = budget,
      )
    ) {
      Log.d(TAG, "CCE skipped: conservative input-size bound is within $budget tokens")
      return messagesJson
    }

    return synchronized(lock) {
      val startedAt = System.nanoTime()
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
          budget,
        ).toString()
        JSONArray(result)
        Log.i(TAG, "CCE completed in " + ((System.nanoTime() - startedAt) / 1_000_000) + " ms at threshold=$budget tokens")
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
}

/**
 * A byte-based fast-path guard. The margin covers role/template overhead; if
 * the estimate is not comfortably below the budget, the exact Python tokenizer
 * remains authoritative.
 */
internal fun canSkipCompaction(
  historyUtf8Bytes: Long,
  queryUtf8Bytes: Long,
  messageCount: Int,
  budget: Int,
): Boolean {
  if (historyUtf8Bytes < 0L || queryUtf8Bytes < 0L || messageCount < 0 || budget < 128) {
    return false
  }
  val conservativeUpperBound =
    historyUtf8Bytes + queryUtf8Bytes + messageCount.toLong() * 32L + 16L
  return conservativeUpperBound <= budget.toLong()
}
