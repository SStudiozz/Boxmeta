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
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.local.ChatRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.google.ai.edge.gallery.runtime.runtimeHelper
import com.google.ai.edge.gallery.runtime.LlamaCppModelHelper
import com.google.ai.edge.gallery.ui.llmchat.CceSettings
import com.box.gallery.GalleryApplication
import com.google.ai.edge.gallery.security.SecurityUtils
import com.google.ai.edge.gallery.customtasks.agentchat.AgentWorkspaceArtifact
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageArtifact
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageAudioClip
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageError
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageLoading
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageText
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageThinking
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageType
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageWarning
import com.google.ai.edge.gallery.ui.common.chat.ChatSide
import com.google.ai.edge.gallery.ui.common.chat.ChatViewModel
import com.google.ai.edge.gallery.ui.llmchat.LocalInferenceForegroundService
import java.util.concurrent.atomic.AtomicBoolean
import com.google.ai.edge.gallery.ui.modelmanager.ModelManagerViewModel
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ToolProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "AGLlmChatViewModel"

@OptIn(ExperimentalApi::class)
open class LlmChatViewModelBase() : ChatViewModel() {

  // Box: Chat persistence — will be injected by Hilt in concrete subclasses
  override lateinit var chatRepository: ChatRepository
  private var currentConversationId: String? = null
  private val conversationMutex = Mutex()
  private val pendingArtifactLock = Any()
  private val pendingWorkspaceArtifacts = mutableListOf<AgentWorkspaceArtifact>()

  internal fun queueWorkspaceArtifact(artifact: AgentWorkspaceArtifact) {
    synchronized(pendingArtifactLock) {
      pendingWorkspaceArtifacts.removeAll { it.relativePath == artifact.relativePath }
      pendingWorkspaceArtifacts.add(artifact)
    }
  }

  private suspend fun persistQueuedWorkspaceArtifacts(repo: ChatRepository, conversationId: String) {
    val artifacts = synchronized(pendingArtifactLock) {
      pendingWorkspaceArtifacts.toList().also { pendingWorkspaceArtifacts.clear() }
    }
    artifacts.forEach { artifact ->
      repo.saveMessage(
        conversationId = conversationId,
        role = "artifact",
        content = ChatMessageArtifact(
          relativePath = artifact.relativePath,
          fileName = artifact.fileName,
          extension = artifact.extension,
          mimeType = artifact.mimeType,
          sizeBytes = artifact.sizeBytes,
          description = artifact.description,
        ).toStorageJson(),
      )
    }
  }

  private val _currentSystemPrompt = MutableStateFlow("")
  val currentSystemPrompt: StateFlow<String> = _currentSystemPrompt.asStateFlow()

  fun setCurrentSystemPrompt(prompt: String) {
    _currentSystemPrompt.value = prompt
  }

  fun updateSystemPrompt(prompt: String) {
    _currentSystemPrompt.value = prompt
    val convId = currentConversationId ?: return
    viewModelScope.launch(Dispatchers.IO) {
      try {
        val conv = chatRepository.getConversationById(convId) ?: return@launch
        chatRepository.updateConversation(conv.copy(systemPrompt = prompt))
      } catch (e: Exception) {
        Log.e(TAG, "Failed to persist system prompt", e)
      }
    }
  }

  suspend fun getConversationById(conversationId: String) =
    chatRepository.getConversationById(conversationId)

  /**
   * Box: Set the current conversation ID for continuing an existing conversation
   */
  fun setCurrentConversationId(conversationId: String) {
    currentConversationId = conversationId
  }

  fun startNewConversation() {
    currentConversationId = null
    _currentSystemPrompt.value = ""
  }

  /**
   * Box: Look up the most recent conversation for a model (for auto-resume).
   */
  suspend fun getLatestConversationForModel(modelName: String): com.google.ai.edge.gallery.data.local.entities.Conversation? {
    return try {
      chatRepository.getLatestConversationForModel(modelName)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to get latest conversation for model", e)
      null
    }
  }

  /**
   * Box: Load conversation history for continuing a conversation
   */
  suspend fun loadConversationHistory(conversationId: String): List<com.google.ai.edge.gallery.data.local.entities.Message>? {
    val repo = chatRepository ?: return null
    return try {
      repo.getMessagesSync(conversationId)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to load conversation history", e)
      null
    }
  }

  /**
   * Box: Persist a user message to the encrypted database.
   */
  private suspend fun persistUserMessage(model: Model, content: String): String? {
    val repo = chatRepository
    return try {
      conversationMutex.withLock {
        val convId = currentConversationId ?: repo.createConversation(
          title = content.take(50),
          taskType = "llm_chat",
          modelName = model.name,
          systemPrompt = _currentSystemPrompt.value,
        ).id.also { currentConversationId = it }
        val safeContent = SecurityUtils.sanitizePrompt(content)
        try {
          repo.saveMessage(conversationId = convId, role = "user", content = safeContent)
        } catch (fkException: android.database.sqlite.SQLiteConstraintException) {
          Log.w(TAG, "Conversation write raced its creation; retrying", fkException)
          delay(100)
          repo.saveMessage(conversationId = convId, role = "user", content = safeContent)
        }
        convId
      }
    } catch (exception: Exception) {
      Log.e(TAG, "Failed to persist user message", exception)
      currentConversationId
    }
  }

  /**
   * Box: Persist an assistant response to the encrypted database.
   */
  private fun persistAssistantMessage(model: Model, content: String, latencyMs: Long = 0) {
    val repo = chatRepository ?: return
    Log.d(TAG, "Attempting to persist assistant message for model: ${model.name}")
    viewModelScope.launch(Dispatchers.IO) {
      try {
        // Use Mutex to ensure thread-safe message saving
        conversationMutex.withLock {
          val convId = currentConversationId
          if (convId == null) {
            Log.w(TAG, "No conversation ID available for assistant message, skipping persistence")
            return@withLock
          }
          
          try {
            repo.saveMessage(
              conversationId = convId,
              role = "assistant",
              content = content,
              latencyMs = latencyMs,
            )
            Log.d(TAG, "Successfully persisted assistant message to conversation: $convId")
            persistQueuedWorkspaceArtifacts(repo, convId)
          } catch (fkException: android.database.sqlite.SQLiteConstraintException) {
            Log.w(TAG, "Foreign key constraint failed for assistant message, conversation might not be committed yet. Retrying...", fkException)
            // Retry after a short delay to ensure conversation is committed
            kotlinx.coroutines.delay(100)
            repo.saveMessage(
              conversationId = convId,
              role = "assistant",
              content = content,
              latencyMs = latencyMs,
            )
            Log.d(TAG, "Successfully persisted assistant message to conversation on retry: $convId")
            persistQueuedWorkspaceArtifacts(repo, convId)
          }
        }
      } catch (e: Exception) {
        Log.e(TAG, "Failed to persist assistant message", e)
      }
    }
  }

  fun generateResponse(
    model: Model,
    input: String,
    images: List<Bitmap> = listOf(),
    audioMessages: List<ChatMessageAudioClip> = listOf(),
    onFirstToken: (Model) -> Unit = {},
    onDone: () -> Unit = {},
    onError: (String) -> Unit,
    allowThinking: Boolean = false,
  ) {
    val accelerator = model.getStringConfigValue(key = ConfigKeys.ACCELERATOR, defaultValue = "")
    viewModelScope.launch(Dispatchers.Default) {
      val requestStartedAtNanos = System.nanoTime()
      val foregroundServiceStarted = AtomicBoolean(false)
      val foregroundServiceStopped = AtomicBoolean(false)
      fun stopBackgroundInference() {
        if (foregroundServiceStarted.get() && foregroundServiceStopped.compareAndSet(false, true)) {
          LocalInferenceForegroundService.stop(GalleryApplication.appContext)
        }
      }
      try {
        LocalInferenceForegroundService.start(GalleryApplication.appContext)
        foregroundServiceStarted.set(true)
      } catch (error: Exception) {
        Log.w(TAG, "Could not start background inference protection; continuing in foreground", error)
      }
      setInProgress(true)
      setPreparing(true)

      // Persist the user turn first so its native KV snapshot has a stable chat ID.
      val cacheSessionId = if (input.isNotEmpty()) {
        persistUserMessage(model, input)
      } else {
        currentConversationId
      }
      val historyTexts = _uiState.value.messagesByModel[model.name]
        .orEmpty()
        .filterIsInstance<ChatMessageText>()
      val priorHistory = if (
        historyTexts.lastOrNull()?.let { it.side == ChatSide.USER && it.content == input } == true
      ) historyTexts.dropLast(1) else historyTexts
      var cacheHistoryJson = JSONArray().apply {
        val systemPrompt = _currentSystemPrompt.value
        if (systemPrompt.isNotBlank()) {
          put(JSONObject().put("role", "system").put("content", systemPrompt))
        }
        priorHistory.forEach { message ->
          put(
            JSONObject()
              .put("role", if (message.side == ChatSide.USER) "user" else "assistant")
              .put("content", message.content)
          )
        }
      }.toString()

      // CCE applies a user-selected token threshold to every text-chat runtime.
      // GGUF receives compacted history through its KV-cache context; LiteRT and
      // PTE are reset and receive a compacted transcript in the next user prompt.
      var inferenceInput = input
      if (priorHistory.isNotEmpty()) {
        try {
          val modelMaxTokens = model.getIntConfigValue(ConfigKeys.MAX_TOKENS, model.llmMaxToken)
          val threshold = CceSettings.getTokenThreshold(
            GalleryApplication.appContext, modelMaxTokens.takeIf { it > 0 }
          )
          val compactedJson = CceCompactor.compact(
            GalleryApplication.appContext, cacheHistoryJson, input, threshold
          )
          if (model.runtimeHelper === LlamaCppModelHelper) {
            cacheHistoryJson = compactedJson
          } else if (JSONArray(compactedJson).toString() != JSONArray(cacheHistoryJson).toString()) {
            // Keep compacted turns as the source for PTE/LiteRT KV rehydration.
            cacheHistoryJson = compactedJson
            val compactedMessages = JSONArray(compactedJson)
            val compactedSystemPrompt = (0 until compactedMessages.length())
              .mapNotNull { compactedMessages.optJSONObject(it) }
              .firstOrNull { it.optString("role") == "system" }
              ?.optString("content")
              .orEmpty()
            val systemInstruction = compactedSystemPrompt.ifBlank { _currentSystemPrompt.value }
            model.runtimeHelper.resetConversation(
              model = model,
              supportImage = images.isNotEmpty(),
              supportAudio = audioMessages.isNotEmpty(),
              systemInstruction = if (systemInstruction.isBlank()) null
                else Contents.of(Content.Text(systemInstruction)),
            )
            Log.i(TAG, "CCE compacted ${model.name} history at $threshold tokens")
          }
        } catch (e: Exception) {
          Log.w(TAG, "CCE compaction failed; retaining original history", e)
        }
      }

      // Loading.
      addMessage(model = model, message = ChatMessageLoading(accelerator = accelerator))

      // Bound readiness waits so failed model loads cannot retain a loading state.
      val modelReady = withTimeoutOrNull(30_000L) {
        while (model.instance == null) delay(100)
        true
      } ?: false
      if (!modelReady) {
        if (getLastMessage(model = model) is ChatMessageLoading) {
          removeLastMessage(model = model)
        }
        setInProgress(false)
        setPreparing(false)
        stopBackgroundInference()
        onError("Model initialization did not complete within 30 seconds.")
        return@launch
      }
      // Run inference immediately once the model is ready. The previous
      // fixed 500 ms pause did not synchronize with any runtime state.
      val audioClips: MutableList<ByteArray> = mutableListOf()
      for (audioMessage in audioMessages) {
        audioClips.add(audioMessage.genByteArrayForWav())
      }

      var firstRun = true
      val start = System.currentTimeMillis()

      try {
        val resultListener: (String, Boolean, String?) -> Unit =
          { partialResult, done, partialThinkingResult ->
            if (partialResult.startsWith("<ctrl")) {
              // Do nothing. Ignore control tokens.
            } else {
              // Remove the last message if it is a "loading" message.
              // This will only be done once.
              val lastMessage = getLastMessage(model = model)
              val wasLoading = lastMessage?.type == ChatMessageType.LOADING
              if (wasLoading) {
                removeLastMessage(model = model)
              }

              val thinkingText = partialThinkingResult
              val isThinking = thinkingText != null && thinkingText.isNotEmpty()
              var currentLastMessage = getLastMessage(model = model)

              // If thinking is enabled, add a thinking message.
              if (isThinking) {
                if (currentLastMessage?.type != ChatMessageType.THINKING) {
                  addMessage(
                    model = model,
                    message =
                      ChatMessageThinking(
                        content = "",
                        inProgress = true,
                        side = ChatSide.AGENT,
                        accelerator = accelerator,
                        hideSenderLabel =
                          currentLastMessage?.type == ChatMessageType.COLLAPSABLE_PROGRESS_PANEL,
                      ),
                  )
                }
                updateLastThinkingMessageContentIncrementally(
                  model = model,
                  partialContent = thinkingText!!,
                )
              } else {
                if (currentLastMessage?.type == ChatMessageType.THINKING) {
                  val thinkingMsg = currentLastMessage as ChatMessageThinking
                  if (thinkingMsg.inProgress) {
                    replaceLastMessage(
                      model = model,
                      message =
                        ChatMessageThinking(
                          content = thinkingMsg.content,
                          inProgress = false,
                          side = thinkingMsg.side,
                          accelerator = thinkingMsg.accelerator,
                          hideSenderLabel = thinkingMsg.hideSenderLabel,
                        ),
                      type = ChatMessageType.THINKING,
                    )
                  }
                }
                currentLastMessage = getLastMessage(model = model)
                if (
                  currentLastMessage?.type != ChatMessageType.TEXT ||
                    currentLastMessage.side != ChatSide.AGENT
                ) {
                  // Add an empty message that will receive streaming results.
                  addMessage(
                    model = model,
                    message =
                      ChatMessageText(
                        content = "",
                        side = ChatSide.AGENT,
                        accelerator = accelerator,
                        hideSenderLabel =
                          currentLastMessage?.type == ChatMessageType.COLLAPSABLE_PROGRESS_PANEL ||
                            currentLastMessage?.type == ChatMessageType.THINKING,
                      ),
                  )
                }

                // Incrementally update the streamed partial results.
                val latencyMs: Long = if (done) System.currentTimeMillis() - start else -1
                if (partialResult.isNotEmpty() || wasLoading || done) {
                  updateLastTextMessageContentIncrementally(
                    model = model,
                    partialContent = partialResult,
                    latencyMs = latencyMs.toFloat(),
                  )
                }
              }

              if (firstRun) {
                firstRun = false
                Log.i(
                  TAG,
                  "Inference time to first callback: " +
                    ((System.nanoTime() - requestStartedAtNanos) / 1_000_000) + " ms",
                )
                setPreparing(false)
                onFirstToken(model)
              }

              if (done) {
                val finalLastMessage = getLastMessage(model = model)
                if (finalLastMessage?.type == ChatMessageType.THINKING) {
                  val thinkingMsg = finalLastMessage as ChatMessageThinking
                  if (thinkingMsg.inProgress) {
                    replaceLastMessage(
                      model = model,
                      message =
                        ChatMessageThinking(
                          content = thinkingMsg.content,
                          inProgress = false,
                          side = thinkingMsg.side,
                          accelerator = thinkingMsg.accelerator,
                          hideSenderLabel = thinkingMsg.hideSenderLabel,
                        ),
                      type = ChatMessageType.THINKING,
                    )
                  }
                }
                setInProgress(false)
                stopBackgroundInference()
                onDone()

                // Box: Persist assistant response to encrypted DB
                val assistantMsg = getLastMessageWithTypeAndSide(model, ChatMessageType.TEXT, ChatSide.AGENT)
                if (assistantMsg is ChatMessageText && assistantMsg.content.isNotEmpty()) {
                  persistAssistantMessage(model, assistantMsg.content, assistantMsg.latencyMs.toLong())
                }
              }
            }
          }

        val cleanUpListener: () -> Unit = {
          setInProgress(false)
          setPreparing(false)
        }

        val errorListener: (String) -> Unit = { message ->
          Log.e(TAG, "Error occurred while running inference")
          setInProgress(false)
          setPreparing(false)
          stopBackgroundInference()
          onError(message)
        }

        val enableThinking =
          allowThinking &&
            model.getBooleanConfigValue(key = ConfigKeys.ENABLE_THINKING, defaultValue = false)
        val extraContext = mutableMapOf<String, String>()
        if (enableThinking) extraContext["enable_thinking"] = "true"
        if (!cacheSessionId.isNullOrBlank()) {
          extraContext["kv_cache_session_id"] = cacheSessionId
          extraContext["kv_cache_history"] = cacheHistoryJson
          extraContext["kv_cache_system_prompt"] = _currentSystemPrompt.value
        }

        model.runtimeHelper.runInference(
          model = model,
          input = inferenceInput,
          images = images,
          audioClips = audioClips,
          resultListener = resultListener,
          cleanUpListener = cleanUpListener,
          onError = errorListener,
          coroutineScope = viewModelScope,
          extraContext = extraContext,
        )
      } catch (e: Exception) {
        Log.e(TAG, "Error occurred while running inference", e)
        setInProgress(false)
        setPreparing(false)
        stopBackgroundInference()
        onError(e.message ?: "")
      }
    }
  }

  fun stopResponse(model: Model) {
    Log.d(TAG, "Stopping response for model ${model.name}...")
    if (getLastMessage(model = model) is ChatMessageLoading) {
      removeLastMessage(model = model)
    }
    setInProgress(false)
    model.runtimeHelper.stopResponse(model)
    LocalInferenceForegroundService.stop(GalleryApplication.appContext)
    Log.d(TAG, "Done stopping response")
  }

  fun resetSession(
    task: Task,
    model: Model,
    systemInstruction: Contents? = null,
    tools: List<ToolProvider> = listOf(),
    supportImage: Boolean = false,
    supportAudio: Boolean = false,
    onDone: () -> Unit = {},
    enableConversationConstrainedDecoding: Boolean = false,
  ) {
    viewModelScope.launch(Dispatchers.Default) {
      setIsResettingSession(true)
      clearAllMessages(model = model)
      stopResponse(model = model)
      // Reset is a new conversation: don't attach future messages to the old DB chat.
      currentConversationId = null

      val resetSucceeded = try {
        withTimeoutOrNull(15_000L) {
          while (true) {
            try {
              model.runtimeHelper.resetConversation(
                model = model,
                supportImage = supportImage,
                supportAudio = supportAudio,
                systemInstruction = systemInstruction,
                tools = tools,
                enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
              )
              return@withTimeoutOrNull true
            } catch (cancelled: CancellationException) {
              throw cancelled
            } catch (error: Exception) {
              Log.d(TAG, "Failed to reset session; retrying", error)
              delay(200)
            }
          }
          @Suppress("UNREACHABLE_CODE")
          false
        } ?: false
      } finally {
        setIsResettingSession(false)
      }
      if (!resetSucceeded) {
        addMessage(
          model = model,
          message = ChatMessageError(content = "Session reset timed out. Reinitialize the model and retry."),
        )
        return@launch
      }
      onDone()
    }
  }

  fun runAgain(
    model: Model,
    message: ChatMessageText,
    onError: (String) -> Unit,
    allowThinking: Boolean = false,
  ) {
    viewModelScope.launch(Dispatchers.Default) {
      // Bound readiness wait so a failed model load cannot suspend run-again forever.
      val modelReady = withTimeoutOrNull(30_000L) {
        while (model.instance == null) delay(100)
        true
      } ?: false
      if (!modelReady) {
        onError("Model initialization did not complete within 30 seconds.")
        return@launch
      }

      // Clone the clicked message and add it.
      addMessage(model = model, message = message.clone())

      // Run inference.
      generateResponse(
        model = model,
        input = message.content,
        onError = onError,
        allowThinking = allowThinking,
      )
    }
  }

  fun handleError(
    context: Context,
    task: Task,
    model: Model,
    modelManagerViewModel: ModelManagerViewModel,
    errorMessage: String,
  ) {
    // Remove the "loading" message.
    if (getLastMessage(model = model) is ChatMessageLoading) {
      removeLastMessage(model = model)
    }

    // Show error message.
    addMessage(model = model, message = ChatMessageError(content = errorMessage))

    // Clean up and re-initialize.
    viewModelScope.launch(Dispatchers.Default) {
      modelManagerViewModel.cleanupModel(
        context = context,
        task = task,
        model = model,
        onDone = {
          modelManagerViewModel.initializeModel(context = context, task = task, model = model)

          // Add a warning message for re-initializing the session.
          addMessage(
            model = model,
            message = ChatMessageWarning(content = "Session re-initialized"),
          )
        },
      )
    }
  }
}

@HiltViewModel class LlmChatViewModel @Inject constructor(
  repo: ChatRepository
) : LlmChatViewModelBase() {
  init { chatRepository = repo }
}

@HiltViewModel class LlmAskImageViewModel @Inject constructor(
  repo: ChatRepository
) : LlmChatViewModelBase() {
  init { chatRepository = repo }
}

@HiltViewModel class LlmAskAudioViewModel @Inject constructor(
  repo: ChatRepository
) : LlmChatViewModelBase() {
  init { chatRepository = repo }
}
