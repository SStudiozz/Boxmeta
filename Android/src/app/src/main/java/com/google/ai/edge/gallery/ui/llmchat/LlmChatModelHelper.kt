/*
 * Copyright 2025 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.ui.llmchat

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.gallery.common.cleanUpMediapipeTaskErrorMessage
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DEFAULT_MAX_TOKEN
import com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE
import com.google.ai.edge.gallery.data.DEFAULT_TOPK
import com.google.ai.edge.gallery.data.DEFAULT_TOPP
import com.google.ai.edge.gallery.data.DEFAULT_VISION_ACCELERATOR
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.runtime.CleanUpListener
import com.google.ai.edge.gallery.runtime.LlmModelHelper
import com.google.ai.edge.gallery.runtime.ResultListener
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.ExecutorStats
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope

private const val TAG = "AGLlmChatModelHelper"

data class LlmModelInstance(
  val engine: Engine,
  var conversation: Conversation,
  var conversationConfig: ConversationConfig,
  var enableConversationConstrainedDecoding: Boolean,
  val lastCumulativeDecodeTokens: AtomicLong = AtomicLong(0L),
  val sessionLock: Any = Any(),
  var activeSessionId: String? = null,
  var sessionInitialized: Boolean = false,
)

object LlmChatModelHelper : LlmModelHelper {
  // Indexed by model name.
  private val cleanUpListeners = ConcurrentHashMap<String, CleanUpListener>()
  private val conversationCreationLock = Any()
  private val engineCreationLock = Any()

  @OptIn(ExperimentalApi::class) // opt-in experimental flags
  override fun initialize(
    context: Context,
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    onDone: (String) -> Unit,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    coroutineScope: CoroutineScope?,
  ) {
    // Prepare options.
    val maxTokens =
      model.getIntConfigValue(key = ConfigKeys.MAX_TOKENS, defaultValue = DEFAULT_MAX_TOKEN)
    val topK = model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
    val topP = model.getFloatConfigValue(key = ConfigKeys.TOPP, defaultValue = DEFAULT_TOPP)
    val temperature =
      model.getFloatConfigValue(key = ConfigKeys.TEMPERATURE, defaultValue = DEFAULT_TEMPERATURE)
    val accelerator =
      model.getStringConfigValue(key = ConfigKeys.ACCELERATOR, defaultValue = Accelerator.GPU.label)
    val visionAccelerator =
      model.getStringConfigValue(
        key = ConfigKeys.VISION_ACCELERATOR,
        defaultValue = DEFAULT_VISION_ACCELERATOR.label,
      )
    val visionBackend =
      when (visionAccelerator) {
        Accelerator.CPU.label -> Backend.CPU()
        Accelerator.GPU.label -> Backend.GPU()
        Accelerator.NPU.label, Accelerator.TPU.label ->
          Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
        else -> Backend.GPU()
      }
    val shouldEnableImage = supportImage
    val shouldEnableAudio = supportAudio
    val preferredBackend =
      when (accelerator) {
        Accelerator.CPU.label -> Backend.CPU()
        Accelerator.GPU.label -> Backend.GPU()
        Accelerator.NPU.label, Accelerator.TPU.label ->
          Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
        else -> Backend.CPU()
      }
    Log.d(TAG, "Preferred backend: $preferredBackend")

    val modelPath = model.getPath(context = context)
    val engineConfig =
      EngineConfig(
        modelPath = modelPath,
        backend = preferredBackend,
        visionBackend = if (shouldEnableImage) visionBackend else null, // must be GPU for Gemma 3n
        audioBackend = if (shouldEnableAudio) Backend.CPU() else null, // must be CPU for Gemma 3n
        maxNumTokens = maxTokens,
        cacheDir =
          if (modelPath.startsWith("/data/local/tmp"))
            context.getExternalFilesDir(null)?.absolutePath
          else null,
      )

    // Create an instance of LiteRT LM engine and conversation.
    var engine: Engine? = null
    var conversation: Conversation? = null
    try {
      val loadedEngine = synchronized(engineCreationLock) {
        val previousBenchmarkFlag = ExperimentalFlags.enableBenchmark
        ExperimentalFlags.enableBenchmark = true
        try {
          Engine(engineConfig).also { it.initialize() }
        } finally {
          ExperimentalFlags.enableBenchmark = previousBenchmarkFlag
        }
      }
      engine = loadedEngine

      val conversationConfig = ConversationConfig(
        samplerConfig =
          if (preferredBackend is Backend.NPU) null else SamplerConfig(
            topK = topK,
            topP = topP.toDouble(),
            temperature = temperature.toDouble(),
          ),
        systemInstruction = systemInstruction,
        tools = tools,
      )
      val createdConversation = synchronized(conversationCreationLock) {
        ExperimentalFlags.enableConversationConstrainedDecoding =
          enableConversationConstrainedDecoding
        try {
          loadedEngine.createConversation(conversationConfig)
        } finally {
          ExperimentalFlags.enableConversationConstrainedDecoding = false
        }
      }
      conversation = createdConversation
      model.instance = LlmModelInstance(
        engine = loadedEngine,
        conversation = createdConversation,
        conversationConfig = conversationConfig,
        enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
      )
    } catch (e: Exception) {
      runCatching { conversation?.close() }
      runCatching { engine?.close() }
      model.instance = null
      onDone(cleanUpMediapipeTaskErrorMessage(e.message ?: "Unknown error"))
      return
    }
    onDone("")
  }

  @OptIn(ExperimentalApi::class)
  override fun resetConversation(
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
  ) {
    val instance = model.instance as? LlmModelInstance ?: return
    try {
      Log.d(TAG, "Resetting conversation for model '${model.name}'")
      val engine = instance.engine
      val topK = model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
      val topP = model.getFloatConfigValue(key = ConfigKeys.TOPP, defaultValue = DEFAULT_TOPP)
      val temperature =
        model.getFloatConfigValue(key = ConfigKeys.TEMPERATURE, defaultValue = DEFAULT_TEMPERATURE)
      val accelerator = model.getStringConfigValue(
        key = ConfigKeys.ACCELERATOR,
        defaultValue = Accelerator.GPU.label,
      )

      val replacement = synchronized(conversationCreationLock) {
        ExperimentalFlags.enableConversationConstrainedDecoding =
          enableConversationConstrainedDecoding
        try {
          engine.createConversation(
            ConversationConfig(
              samplerConfig =
                if (accelerator == Accelerator.NPU.label) null else SamplerConfig(
                  topK = topK,
                  topP = topP.toDouble(),
                  temperature = temperature.toDouble(),
                ),
              systemInstruction = systemInstruction,
              tools = tools,
            )
          )
        } finally {
          ExperimentalFlags.enableConversationConstrainedDecoding = false
        }
      }

      // Swap under the same lock used by inference/session restoration and cleanup.
      synchronized(instance.sessionLock) {
        val previous = instance.conversation
        instance.conversation = replacement
        instance.conversationConfig = ConversationConfig(
          samplerConfig =
            if (accelerator == Accelerator.NPU.label) null else SamplerConfig(
              topK = topK,
              topP = topP.toDouble(),
              temperature = temperature.toDouble(),
            ),
          systemInstruction = systemInstruction,
          tools = tools,
        )
        instance.enableConversationConstrainedDecoding = enableConversationConstrainedDecoding
        instance.activeSessionId = null
        instance.sessionInitialized = false
        instance.lastCumulativeDecodeTokens.set(0L)
        runCatching { previous.close() }
      }
      Log.d(TAG, "Resetting done")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to reset conversation; preserving the active instance", e)
    }
  }

  override fun cleanUp(model: Model, onDone: () -> Unit) {
    val instance = model.instance as? LlmModelInstance
    if (instance != null) model.instance = null

    try {
      if (instance != null) {
        synchronized(instance.sessionLock) {
          runCatching { instance.conversation.cancelProcess() }
          try {
            instance.conversation.close()
          } catch (e: Exception) {
            Log.e(TAG, "Failed to close the conversation: ${e.message}")
          }
          try {
            instance.engine.close()
          } catch (e: Exception) {
            Log.e(TAG, "Failed to close the engine: ${e.message}")
          }
          instance.sessionInitialized = false
          instance.activeSessionId = null
        }
      }
    } finally {
      try {
        cleanUpListeners.remove(model.name)?.invoke()
      } catch (e: Exception) {
        Log.e(TAG, "LiteRT cleanup listener failed", e)
      } finally {
        onDone()
      }
    }
    Log.d(TAG, "Clean up done.")
  }

  override fun stopResponse(model: Model) {
    val instance = model.instance as? LlmModelInstance ?: return
    synchronized(instance.sessionLock) {
      instance.conversation.cancelProcess()
    }
  }

  override fun runInference(
    model: Model,
    input: String,
    resultListener: ResultListener,
    cleanUpListener: CleanUpListener,
    onError: (message: String) -> Unit,
    images: List<Bitmap>,
    audioClips: List<ByteArray>,
    coroutineScope: CoroutineScope?,
    extraContext: Map<String, String>?,
  ) {
    val instance = model.instance as? LlmModelInstance
    if (instance == null) {
      onError("LlmModelInstance is not initialized.")
      return
    }

    // Each inference owns one cleanup callback. The atomic guard lets model cleanup
    // race inference completion without invoking the callback twice or retaining it.
    val cleanupCalled = AtomicBoolean(false)
    val cleanupOnce: CleanUpListener = {
      if (cleanupCalled.compareAndSet(false, true)) cleanUpListener()
    }
    cleanUpListeners[model.name] = cleanupOnce
    fun finishCleanup() {
      cleanUpListeners.remove(model.name, cleanupOnce)
      cleanupOnce()
    }

    val sessionId = extraContext?.get("kv_cache_session_id")?.takeIf { it.isNotBlank() }
    val historyJson = extraContext?.get("kv_cache_history")
    val sessionSystemPrompt = extraContext?.get("kv_cache_system_prompt")
    var replayingSavedHistory = false
    val conversation = try {
      synchronized(instance.sessionLock) {
        val isNewSession = !instance.sessionInitialized ||
          instance.activeSessionId != sessionId
        if (isNewSession) {
          val restoredConfig = instance.conversationConfig.copy(
            systemInstruction = SavedConversationContext.systemInstruction(
              historyJson,
              sessionSystemPrompt,
            )
          )
          val replacement = synchronized(conversationCreationLock) {
            ExperimentalFlags.enableConversationConstrainedDecoding =
              instance.enableConversationConstrainedDecoding
            try {
              instance.engine.createConversation(restoredConfig)
            } finally {
              ExperimentalFlags.enableConversationConstrainedDecoding = false
            }
          }
          val previous = instance.conversation
          instance.conversation = replacement
          instance.conversationConfig = restoredConfig
          instance.activeSessionId = sessionId
          instance.sessionInitialized = true
          instance.lastCumulativeDecodeTokens.set(0L)
          replayingSavedHistory = !historyJson.isNullOrBlank() &&
            SavedConversationContext.buildPrompt(historyJson, input) != input
          runCatching { previous.cancelProcess() }
          runCatching { previous.close() }
        }
        instance.conversation
      }
    } catch (error: Exception) {
      onError("Unable to restore LiteRT conversation: " + (error.message ?: "unknown error"))
      finishCleanup()
      return
    }
    val effectiveInput = if (replayingSavedHistory) {
      SavedConversationContext.buildPrompt(historyJson, input)
    } else {
      input
    }
    val maxOutputTokens = model.getIntConfigValue(
      key = ConfigKeys.MAX_TOKENS,
      defaultValue = DEFAULT_MAX_TOKEN,
    ).coerceIn(1, 4096)

    val contents = mutableListOf<Content>()
    for (image in images) {
      contents.add(Content.ImageBytes(image.toPngByteArray()))
    }
    for (audioClip in audioClips) {
      contents.add(Content.AudioBytes(audioClip))
    }
    // add the text after image and audio for the accurate last token
    if (effectiveInput.trim().isNotEmpty()) {
      // Put the restored transcript after multimodal payloads, preserving the model's
      // "last text is the user query" prompt convention.
      contents.add(Content.Text(effectiveInput))
    }

    fun finishInferenceSuccessfully() {
      try {
        resultListener("", true, null)
      } finally {
        finishCleanup()
      }
    }

    fun finishInferenceWithError(throwable: Throwable) {
      try {
        if (throwable is CancellationException) {
          Log.i(TAG, "The inference is cancelled.")
          resultListener("", true, null)
        } else {
          Log.e(TAG, "LiteRT inference failed", throwable)
          onError("Error: " + throwable.message)
        }
        // Stop/failure may have advanced KV partially. Replace it so the next turn
        // rebuilds from the last persisted transcript rather than reusing stale state.
        synchronized(instance.sessionLock) {
          // A late callback from a switched-away session must not replace the new
          // session's Conversation or clear its cache identity.
          if (instance.conversation === conversation) {
            val replacement = runCatching {
              synchronized(conversationCreationLock) {
                ExperimentalFlags.enableConversationConstrainedDecoding =
                  instance.enableConversationConstrainedDecoding
                try {
                  instance.engine.createConversation(instance.conversationConfig)
                } finally {
                  ExperimentalFlags.enableConversationConstrainedDecoding = false
                }
              }
            }.getOrNull()
            if (replacement != null) {
              val previous = instance.conversation
              instance.conversation = replacement
              instance.sessionInitialized = false
              instance.activeSessionId = null
              instance.lastCumulativeDecodeTokens.set(0L)
              runCatching { previous.close() }
            }
          }
        }
      } finally {
        finishCleanup()
      }
    }

    fun sendPass(passContents: Contents, passTokenLimit: Int, allowContinuation: Boolean) {
      try {
        conversation.sendMessageStream(
          passContents,
          object : MessageCallback {
            private var hitOutputLimit = false
            private var passOutputTokens = 0L
            private val passStartedAtNanos = System.nanoTime()

            override fun onMessage(message: Message) {
              val finishReason = message.finishReason
              if (finishReason != null) {
                val cumulativeTokens = message.executorStats?.generatedDecodeTokenCount()
                if (cumulativeTokens != null) {
                  val previousTokens = instance.lastCumulativeDecodeTokens.getAndSet(cumulativeTokens)
                  val passTokens = generatedTokenDelta(cumulativeTokens, previousTokens)
                  passOutputTokens = passTokens
                  hitOutputLimit = allowContinuation &&
                    shouldContinueLiteRtAfterLimit(
                      finishReason = finishReason,
                      generatedTokens = passTokens,
                      maxOutputTokens = passTokenLimit,
                    )
                  Log.d(
                    TAG,
                    "LiteRT turn ended: reason=" + finishReason +
                      ", generated=" + passTokens +
                      ", limit=" + passTokenLimit +
                      ", continue=" + hitOutputLimit,
                  )
                } else {
                  Log.w(TAG, "LiteRT did not return executor token metrics; continuation disabled.")
                }
              } else {
                val responseText = message.toString()
                if (responseText.isNotEmpty() || message.channels["thought"] != null) {
                  resultListener(responseText, false, message.channels["thought"])
                }
              }
            }

            override fun onDone() {
              val elapsedSeconds =
                ((System.nanoTime() - passStartedAtNanos).toDouble() / 1_000_000_000.0)
                  .coerceAtLeast(0.001)
              val wallClockTokensPerSecond = passOutputTokens / elapsedSeconds
              val kvTokenCount = runCatching { conversation.getTokenCount() }.getOrNull()
              Log.i(
                TAG,
                "LiteRT performance: output_tokens=$passOutputTokens " +
                  "wall_clock_tps=${String.format(java.util.Locale.US, "%.2f", wallClockTokensPerSecond)} " +
                  "kv_tokens=$kvTokenCount elapsed_s=${String.format(java.util.Locale.US, "%.2f", elapsedSeconds)}",
              )
              if (allowContinuation && hitOutputLimit && !cleanupCalled.get() &&
                instance.conversation === conversation
              ) {
                Log.i(TAG, "LiteRT output cap reached; continuing once for 15 tokens.")
                sendPass(
                  Contents.of(
                    "Continue the previous answer exactly where it stopped. " +
                      "Do not repeat earlier text or add an introduction. Finish the current thought."
                  ),
                  passTokenLimit = 15,
                  allowContinuation = false,
                )
              } else {
                finishInferenceSuccessfully()
              }
            }

            override fun onError(throwable: Throwable) {
              finishInferenceWithError(throwable)
            }
          },
          extraContext ?: emptyMap(),
          maxOutputToken = passTokenLimit,
        )
      } catch (error: Exception) {
        finishInferenceWithError(error)
      }
    }

    sendPass(
      passContents = Contents.of(contents),
      passTokenLimit = maxOutputTokens,
      allowContinuation = true,
    )
  }

  private fun Bitmap.toPngByteArray(): ByteArray {
    val stream = ByteArrayOutputStream()
    this.compress(Bitmap.CompressFormat.PNG, 100, stream)
    return stream.toByteArray()
  }
}
