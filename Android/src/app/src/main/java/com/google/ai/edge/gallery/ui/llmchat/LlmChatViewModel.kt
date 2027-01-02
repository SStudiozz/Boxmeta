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
import android.app.ActivityManager
import android.os.Build
import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.local.ChatRepository
import com.google.ai.edge.gallery.data.local.entities.Message
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import com.google.ai.edge.gallery.runtime.runtimeHelper
import com.google.ai.edge.gallery.runtime.LlamaCppModelHelper
import com.google.ai.edge.gallery.ui.llmchat.CceSettings
import com.box.gallery.GalleryApplication
import com.google.ai.edge.gallery.security.SecurityUtils
import com.google.ai.edge.gallery.customtasks.agentchat.AgentWorkspaceArtifact
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageArtifact
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageAudioClip
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageError
import com.google.ai.edge.gallery.ui.common.chat.InferenceDebugStats
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageLoading
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageText
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageThinking
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageType
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageWarning
import com.google.ai.edge.gallery.ui.common.chat.ChatSide
import com.google.ai.edge.gallery.ui.common.chat.ChatViewModel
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
  @Volatile private var activeInferenceModel: Model? = null

  init {
    viewModelScope.launch {
      InferenceForegroundServiceSignals.stopRequests.collect {
        activeInferenceModel?.let { activeModel -> stopResponse(activeModel) }
      }
    }
  }

  private fun startForegroundInference(model: Model) {
    activeInferenceModel = model
    runCatching {
      InferenceForegroundService.start(GalleryApplication.appContext, model.name)
    }.onFailure { error ->
      activeInferenceModel = null
      Log.w(TAG, "Could not start background inference service; continuing in foreground.", error)
    }
  }

  private fun stopForegroundInference(model: Model? = null) {
    val activeModel = activeInferenceModel
    if (model == null || activeModel == null || activeModel.name == model.name) {
      activeInferenceModel = null
      runCatching { InferenceForegroundService.stop(GalleryApplication.appContext) }
    }
  }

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
  private val _isCompactingContext = MutableStateFlow(false)
  val isCompactingContext: StateFlow<Boolean> = _isCompactingContext.asStateFlow()
  private val _contextCompactionStatus = MutableStateFlow("")
  val contextCompactionStatus: StateFlow<String> = _contextCompactionStatus.asStateFlow()
  val currentSystemPrompt: StateFlow<String> = _currentSystemPrompt.asStateFlow()

  /** Build the text transcript used by CCE and the runtime cache. */
  private fun buildContextHistoryJson(model: Model): String {
    val messages = _uiState.value.messagesByModel[model.name].orEmpty()
    return JSONArray().apply {
      val systemPrompt = _currentSystemPrompt.value
      if (systemPrompt.isNotBlank()) {
        put(JSONObject().put("role", "system").put("content", systemPrompt))
      }
      messages.forEach { message ->
        when (message) {
          is ChatMessageText -> put(
            JSONObject()
              .put("role", if (message.side == ChatSide.USER) "user" else "assistant")
              .put("content", message.content)
          )
          is ChatMessageArtifact -> put(
            JSONObject()
              .put("role", "assistant")
              .put("workspace_artifact_ref", true)
              .put(
                "content",
                "Attached workspace artifact card (file exists in /workspace): " +
                  "name=${message.fileName}; path=/workspace/${message.relativePath}; " +
                  "mime=${message.mimeType}; size_bytes=${message.sizeBytes}; " +
                  "description=${message.description}. " +
                  "This is a historical attachment reference, not the file contents. " +
                  "Do not assume a file's contents from its name or description."
              )
          )
          else -> Unit
        }
      }
    }.toString()
  }

  /** Exact CCE-tokenizer count for the visible transcript; call from a worker dispatcher. */
  fun estimateContextTokens(model: Model): Int = runCatching {
    CceCompactor.countTokens(GalleryApplication.appContext, buildContextHistoryJson(model))
  }.getOrDefault(0)

  /**
   * Apply a compacted CCE transcript to both the live chat and encrypted Room history.
   * The compacted system memory is represented as an assistant memory turn so subsequent
   * transcript rebuilds retain it without overwriting the user's actual system prompt.
   */
  private suspend fun applyCompactedHistory(
    model: Model,
    compactedJson: String,
    trailingUserText: String? = null,
  ): Int {
    val array = JSONArray(compactedJson)
    val systemText = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
      .firstOrNull { it.optString("role") == "system" }?.optString("content").orEmpty()
    val originalSystem = _currentSystemPrompt.value
    val memory = if (originalSystem.isNotBlank()) {
      systemText.removePrefix(originalSystem).trim()
    } else systemText.trim()

    val preservedAttachmentMessages = _uiState.value.messagesByModel[model.name].orEmpty()
      .filter { message ->
        message.type in setOf(
          ChatMessageType.ARTIFACT,
          ChatMessageType.IMAGE,
          ChatMessageType.IMAGE_WITH_HISTORY,
          ChatMessageType.AUDIO_CLIP,
        )
      }

    val compactedMessages = mutableListOf<ChatMessageText>()
    if (memory.isNotBlank()) {
      compactedMessages.add(ChatMessageText(
        content = "Conversation memory (condensed earlier context):\n$memory",
        side = ChatSide.AGENT,
        latencyMs = -1f,
      ))
    }
    for (index in 0 until array.length()) {
      val item = array.optJSONObject(index) ?: continue
      val role = item.optString("role")
      val content = item.optString("content")
      if (content.isBlank()) continue
      when (role) {
        "user" -> compactedMessages.add(ChatMessageText(content, ChatSide.USER))
        "assistant" -> compactedMessages.add(ChatMessageText(content, ChatSide.AGENT))
      }
    }
    if (!trailingUserText.isNullOrBlank()) {
      compactedMessages.add(ChatMessageText(trailingUserText, ChatSide.USER))
    }
    check(compactedMessages.isNotEmpty()) { "Compaction produced no reusable conversation messages." }

    val conversationId = currentConversationId
    if (!conversationId.isNullOrBlank()) {
      conversationMutex.withLock {
        val previousRows = chatRepository.getMessagesSync(conversationId)
        val preservedRows = previousRows.filter { it.role !in setOf("user", "assistant", "system") }
        val timestampBase = System.currentTimeMillis()
        val rewrittenRows = compactedMessages.mapIndexed { index, message ->
          Message(
            conversationId = conversationId,
            role = if (message.side == ChatSide.USER) "user" else "assistant",
            content = message.content,
            timestamp = timestampBase + index,
          )
        }
        val retainedRows = preservedRows.mapIndexed { index, row ->
          row.copy(timestamp = timestampBase + rewrittenRows.size + index)
        }
        chatRepository.replaceMessagesForConversation(
          conversationId,
          rewrittenRows + retainedRows,
        )
      }
    }
    // Update the live UI only after the durable transcript replacement succeeds.
    replaceAllMessages(model, compactedMessages + preservedAttachmentMessages)
    return CceCompactor.countTokens(GalleryApplication.appContext, buildContextHistoryJson(model))
  }

  /** Automatically compact immediately after a completed response crosses the chosen threshold. */
  private suspend fun compactContextIfThresholdReached(model: Model) {
    if (_uiState.value.inProgress || _isCompactingContext.value) return
    val originalJson = buildContextHistoryJson(model)
    val before = CceCompactor.countTokens(GalleryApplication.appContext, originalJson)
    val threshold = CceSettings.getTokenThreshold(GalleryApplication.appContext)
    if (before < threshold) return

    _isCompactingContext.value = true
    try {
      val compactedJson = CceCompactor.compact(
        GalleryApplication.appContext, originalJson, "", threshold
      )
      if (compactedJson == originalJson) {
        _contextCompactionStatus.value =
          "Context reached $threshold tokens, but CCE could not reduce this transcript yet."
        return
      }
      val compactedTokens = CceCompactor.countTokens(GalleryApplication.appContext, compactedJson)
      if (compactedTokens >= before) return
      val after = applyCompactedHistory(model, compactedJson)
      if (model.runtimeHelper !== LlamaCppModelHelper) {
        model.runtimeHelper.resetConversation(
          model = model,
          systemInstruction = _currentSystemPrompt.value.takeIf { it.isNotBlank() }
            ?.let { Contents.of(Content.Text(it)) },
        )
      }
      _contextCompactionStatus.value =
        "Automatically compacted $before → $after tokens at the $threshold-token limit."
      Log.i(TAG, "Automatic post-response CCE compaction: $before -> $after tokens for ${model.name}")
    } catch (error: Exception) {
      Log.e(TAG, "Automatic context compaction failed", error)
      _contextCompactionStatus.value = "Automatic compaction failed; the original conversation was kept."
    } finally {
      _isCompactingContext.value = false
    }
  }

  /** Manually compact the active chat regardless of whether its automatic threshold was reached. */
  fun compactContextNow(model: Model) {
    if (_uiState.value.inProgress || _isCompactingContext.value) {
      _contextCompactionStatus.value = "Stop generation before compacting the conversation."
      return
    }
    viewModelScope.launch(Dispatchers.Default) {
      _isCompactingContext.value = true
      _contextCompactionStatus.value = "Compacting conversation…"
      try {
        val originalJson = buildContextHistoryJson(model)
        val before = CceCompactor.countTokens(GalleryApplication.appContext, originalJson)
        val threshold = CceSettings.getTokenThreshold(GalleryApplication.appContext)
        val compactedJson = CceCompactor.compact(
          GalleryApplication.appContext, originalJson, "Continue the conversation", threshold, force = true,
        )
        if (compactedJson == originalJson) {
          _contextCompactionStatus.value = "Nothing could be compacted yet (at least two substantial turns are needed)."
          return@launch
        }
        val compactedTokens = CceCompactor.countTokens(GalleryApplication.appContext, compactedJson)
        if (compactedTokens >= before) {
          _contextCompactionStatus.value = "No token reduction was possible; original context was preserved."
          return@launch
        }
        val after = applyCompactedHistory(model, compactedJson)
        if (model.runtimeHelper !== LlamaCppModelHelper) {
          model.runtimeHelper.resetConversation(
            model = model,
            systemInstruction = _currentSystemPrompt.value.takeIf { it.isNotBlank() }
              ?.let { Contents.of(Content.Text(it)) },
          )
        }
        _contextCompactionStatus.value = "Compacted $before → $after tokens. Earlier context was summarized and recent turns retained."
        Log.i(TAG, "Manual CCE compaction: $before -> $after tokens for ${model.name}")
      } catch (error: Exception) {
        Log.e(TAG, "Manual context compaction failed", error)
        _contextCompactionStatus.value = "Compaction failed; the original conversation was kept."
      } finally {
        _isCompactingContext.value = false
      }
    }
  }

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
        var persisted = false
        // Use Mutex to ensure thread-safe message saving.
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
            persisted = true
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
            persisted = true
          }
        }
        if (persisted) compactContextIfThresholdReached(model)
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
    startForegroundInference(model)
    viewModelScope.launch(Dispatchers.Default) {
      val preparationStartedAt = System.currentTimeMillis()
      setInProgress(true)
      setPreparing(true)

      // Persist the user turn first so its native KV snapshot has a stable chat ID.
      val cacheSessionId = if (input.isNotEmpty()) {
        persistUserMessage(model, input)
      } else {
        currentConversationId
      }
      Log.d(TAG, "[perf] user-turn persistence: ${System.currentTimeMillis() - preparationStartedAt}ms")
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

      // Run CCE only after the user-selected token threshold is reached. The count
      // includes the pending query so compaction occurs before an oversized prefill.
      var inferenceInput = input
      var cceDurationMs = 0L
      if (priorHistory.isNotEmpty()) {
        try {
          val threshold = CceSettings.getTokenThreshold(GalleryApplication.appContext)
          val currentTokens = CceCompactor.countTokens(GalleryApplication.appContext, cacheHistoryJson, input)
          if (currentTokens >= threshold) {
            val cceStartedAt = System.currentTimeMillis()
            val compactedJson = CceCompactor.compact(
              GalleryApplication.appContext, cacheHistoryJson, input, threshold
            )
            cceDurationMs = System.currentTimeMillis() - cceStartedAt
            Log.d(TAG, "[perf] CCE compaction: ${cceDurationMs}ms")
            if (JSONArray(compactedJson).toString() != JSONArray(cacheHistoryJson).toString()) {
              cacheHistoryJson = compactedJson
              applyCompactedHistory(model, compactedJson, trailingUserText = input)
              if (model.runtimeHelper !== LlamaCppModelHelper) {
                val resetStartedAt = System.currentTimeMillis()
                model.runtimeHelper.resetConversation(
                  model = model,
                  supportImage = images.isNotEmpty(),
                  supportAudio = audioMessages.isNotEmpty(),
                  systemInstruction = _currentSystemPrompt.value.takeIf { it.isNotBlank() }
                    ?.let { Contents.of(Content.Text(it)) },
                )
                Log.d(TAG, "[perf] runtime reset after compaction: ${System.currentTimeMillis() - resetStartedAt}ms")
              }
              _contextCompactionStatus.value = "Automatically compacted context at $threshold tokens."
              Log.i(TAG, "Automatically compacted ${model.name} at $currentTokens tokens")
            }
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
        stopForegroundInference(model)
        onError("Model initialization did not complete within 30 seconds.")
        return@launch
      }
      // The model-instance readiness gate above is authoritative; an unconditional
      // half-second sleep only delays every response after the model is already ready.

      Log.d(TAG, "[perf] pre-inference preparation: ${System.currentTimeMillis() - preparationStartedAt}ms")
      // Run inference.
      val audioClips: MutableList<ByteArray> = mutableListOf()
      for (audioMessage in audioMessages) {
        audioClips.add(audioMessage.genByteArrayForWav())
      }

      var firstRun = true
      val start = System.currentTimeMillis()
      var firstCallbackAt = 0L
      val preparationDurationMs = start - preparationStartedAt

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
                firstCallbackAt = System.currentTimeMillis()
                Log.d(TAG, "[perf] time to first callback: ${firstCallbackAt - start}ms")
                firstRun = false
                setPreparing(false)
                onFirstToken(model)
              }

              if (done) {
                Log.d(TAG, "[perf] total inference callback duration: ${System.currentTimeMillis() - start}ms")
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
                stopForegroundInference(model)
                onDone()

                // Box: Persist assistant response to encrypted DB
                val assistantMsg = getLastMessageWithTypeAndSide(model, ChatMessageType.TEXT, ChatSide.AGENT)
                if (assistantMsg is ChatMessageText && assistantMsg.content.isNotEmpty()) {
                  persistAssistantMessage(model, assistantMsg.content, assistantMsg.latencyMs.toLong())
                  val completedText = assistantMsg.content
                  val completedAt = System.currentTimeMillis()
                  val timeToFirstTokenMs = (firstCallbackAt.takeIf { it > 0L } ?: completedAt) - start
                  val totalInferenceMs = completedAt - start
                  val generationMs = (totalInferenceMs - timeToFirstTokenMs).coerceAtLeast(0L)
                  // Token counting happens after decoding so diagnostics never compete with generation.
                  viewModelScope.launch(Dispatchers.Default) {
                    val promptTokens = runCatching {
                      CceCompactor.countTokens(
                        GalleryApplication.appContext,
                        cacheHistoryJson,
                        inferenceInput,
                      )
                    }.getOrDefault(-1)
                    val outputTokens = runCatching {
                      val responseJson = JSONArray().put(
                        JSONObject().put("role", "assistant").put("content", completedText)
                      ).toString()
                      CceCompactor.countTokens(GalleryApplication.appContext, responseJson)
                    }.getOrDefault(-1)
                    val promptTps = if (promptTokens >= 0 && timeToFirstTokenMs > 0L) {
                      promptTokens * 1000.0 / timeToFirstTokenMs
                    } else 0.0
                    val generationTps = if (outputTokens >= 0 && generationMs > 0L) {
                      outputTokens * 1000.0 / generationMs
                    } else 0.0
                    val memoryInfo = ActivityManager.MemoryInfo()
                    (GalleryApplication.appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                      ?.getMemoryInfo(memoryInfo)
                    updateLastTextMessageDebugStats(
                      model = model,
                      expectedContent = completedText,
                      debugStats = InferenceDebugStats(
                        modelName = model.name,
                        runtimeName = "${model.runtimeType} / ${model.runtimeHelper::class.simpleName ?: "runtime"}",
                        accelerator = accelerator.ifBlank { "Runtime default" },
                        promptTokens = promptTokens,
                        outputTokens = outputTokens,
                        timeToFirstTokenMs = timeToFirstTokenMs,
                        totalInferenceMs = totalInferenceMs,
                        generationMs = generationMs,
                        preparationMs = preparationDurationMs,
                        compactionMs = cceDurationMs,
                        promptTokensPerSecond = promptTps,
                        generationTokensPerSecond = generationTps,
                        inputCharacters = inferenceInput.length,
                        outputCharacters = completedText.length,
                        deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                        androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                        availableRamMb = memoryInfo.availMem / (1024L * 1024L),
                        totalRamMb = memoryInfo.totalMem / (1024L * 1024L),
                      ),
                    )
                  }
                }
              }
            }
          }

        val cleanUpListener: () -> Unit = {
          setInProgress(false)
          setPreparing(false)
          stopForegroundInference(model)
        }

        val errorListener: (String) -> Unit = { message ->
          Log.e(TAG, "Error occurred while running inference")
          setInProgress(false)
          setPreparing(false)
          stopForegroundInference(model)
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
        stopForegroundInference(model)
        onError(e.message ?: "")
      }
    }
  }

  fun stopResponse(model: Model) {
    Log.d(TAG, "Stopping response for model ${model.name}...")
    stopForegroundInference(model)
    if (getLastMessage(model = model) is ChatMessageLoading) {
      removeLastMessage(model = model)
    }
    setInProgress(false)
    model.runtimeHelper.stopResponse(model)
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

  override fun onCleared() {
    stopForegroundInference()
    super.onCleared()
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
