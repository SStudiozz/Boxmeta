package com.google.ai.edge.gallery.ui.videogen

import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.runtime.runtimeHelper
import kotlinx.coroutines.CoroutineScope
import java.util.UUID
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Runs the prompt director through the selected local LLM runtime.
 * No network service or remote prompt API is used.
 */
class LocalVideoPromptPlanner(
  private val director: VideoPromptDirector = VideoPromptDirector(),
) {
  suspend fun createPlan(
    model: Model,
    brief: String,
    durationSeconds: Int,
    coroutineScope: CoroutineScope,
  ): VideoPromptPlan {
    require(model.isLlm) { "Select a local text-generation model for prompt planning." }
    require(model.instance != null) { "The selected local text model is not initialized." }
    return director.createPlan(brief, durationSeconds) { instruction ->
      runLocalInference(model, instruction, coroutineScope)
    }
  }

  private suspend fun runLocalInference(
    model: Model,
    instruction: String,
    coroutineScope: CoroutineScope,
  ): String = suspendCancellableCoroutine { continuation ->
    val output = StringBuilder()
    val sessionId = "video_prompt_" + UUID.randomUUID().toString()
    continuation.invokeOnCancellation {
      runCatching { model.runtimeHelper.stopResponse(model) }
    }
    try {
      model.runtimeHelper.runInference(
        model = model,
        input = instruction,
        resultListener = { partialResult, done, _ ->
          if (partialResult.isNotEmpty()) output.append(partialResult)
          if (done && continuation.isActive) {
            continuation.resumeWith(Result.success(output.toString()))
          }
        },
        cleanUpListener = {},
        onError = { message ->
          if (continuation.isActive) {
            continuation.resumeWith(
              Result.failure(IllegalStateException(message.ifBlank { "Local prompt planning failed." }))
            )
          }
        },
        coroutineScope = coroutineScope,
        extraContext = mapOf(
          "kv_cache_session_id" to sessionId,
          "kv_cache_history" to "[]",
          "kv_cache_system_prompt" to "You are a precise visual video-scene planner. Return only the requested JSON scene plan.",
        ),
      )
    } catch (error: Exception) {
      if (continuation.isActive) continuation.resumeWith(Result.failure(error))
    }
  }
}
