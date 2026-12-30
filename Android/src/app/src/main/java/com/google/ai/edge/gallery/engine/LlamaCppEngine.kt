package com.google.ai.edge.gallery.engine

import com.jegly.offlineLLM.smollm.SmolLM
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.measureTime

/**
 * Box: llama.cpp inference engine wrapper.
 * Provides the same lifecycle (load → generate → unload) as LiteRT
 * but backed by llama.cpp via the smollm JNI module.
 */
class LlamaCppEngine {

    private var instance = SmolLM()
    private val stateLock = ReentrantLock()

    // Track load params for resetConversation
    var lastLoadParams: SmolLM.InferenceParams? = null
        private set
    var lastModelPath: String? = null
        private set
    var lastSystemPrompt: String = ""
        private set

    @Volatile
    private var generationJob: Job? = null

    @Volatile
    private var loadJob: Job? = null

    val isModelLoaded = AtomicBoolean(false)

    @Volatile
    var isGenerating = false
        private set

    data class GenerationResult(
        val response: String,
        val tokensPerSecond: Float,
        val durationSeconds: Int,
        val contextLengthUsed: Int,
        val promptPrefillTokensPerSecond: Float = 0f,
    )

    fun loadModel(
        modelPath: String,
        params: SmolLM.InferenceParams = SmolLM.InferenceParams(),
        systemPrompt: String = "",
        conversationHistory: List<Pair<String, String>> = emptyList(),
        onSuccess: () -> Unit,
        onError: (Exception) -> Unit,
    ) {
        // Track for resetConversation
        lastLoadParams = params
        lastModelPath = modelPath
        lastSystemPrompt = systemPrompt

        stateLock.withLock {
            val previousLoad = loadJob
            previousLoad?.cancel()
            loadJob = CoroutineScope(Dispatchers.Default).launch {
                try {
                    previousLoad?.cancelAndJoin()
                    instance.load(modelPath, params)

                    if (systemPrompt.isNotBlank()) {
                        instance.addSystemPrompt(systemPrompt)
                    }

                    for ((role, content) in conversationHistory) {
                        instance.addChatMessage(role, content)
                    }

                    withContext(Dispatchers.Main) {
                        isModelLoaded.set(true)
                        onSuccess()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        onError(e)
                    }
                }
            }
        }
    }

    fun unloadModel(onComplete: () -> Unit = {}) {
        val previousGeneration: Job?
        val previousLoad: Job?
        stateLock.withLock {
            previousGeneration = generationJob
            previousLoad = loadJob
            previousGeneration?.cancel()
            previousLoad?.cancel()
            isModelLoaded.set(false)
            isGenerating = false
        }
        CoroutineScope(Dispatchers.IO).launch {
            previousGeneration?.cancelAndJoin()
            previousLoad?.cancelAndJoin()
            stateLock.withLock {
                try {
                    instance.close()
                } catch (_: Exception) {}
            }
            withContext(Dispatchers.Main.immediate) { onComplete() }
        }
    }

    /**
     * Box: Reset conversation while keeping the model loaded.
     * Closes the current llama.cpp context and re-opens with the same params.
     * This clears the KV cache and chat history without reloading weights from disk.
     */
    fun resetConversation(
        modelPath: String,
        params: SmolLM.InferenceParams = lastLoadParams ?: SmolLM.InferenceParams(),
        systemPrompt: String = "",
        onSuccess: () -> Unit = {},
        onError: (Exception) -> Unit = {},
    ) {
        stateLock.withLock {
            val previousGeneration = generationJob
            val previousLoad = loadJob
            previousGeneration?.cancel()
            isGenerating = false
            isModelLoaded.set(false)

            loadJob = CoroutineScope(Dispatchers.IO).launch {
                try {
                    previousGeneration?.cancelAndJoin()
                    previousLoad?.cancelAndJoin()
                    // Native handles are closed only after generation/load jobs finish.
                    stateLock.withLock {
                        instance.close()
                        instance = SmolLM()
                    }
                    instance.load(modelPath, params)

                    if (systemPrompt.isNotBlank()) {
                        instance.addSystemPrompt(systemPrompt)
                    }

                    isModelLoaded.set(true)
                    withContext(Dispatchers.Main) { onSuccess() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    isModelLoaded.set(false)
                    withContext(Dispatchers.Main) { onError(e) }
                }
            }
        }
    }

    fun generateResponse(
        query: String,
        onToken: (String) -> Unit,
        onComplete: (GenerationResult) -> Unit,
        onCancelled: () -> Unit,
        onError: (Exception) -> Unit,
    ) {
        stateLock.withLock {
            if (!isModelLoaded.get()) {
                onError(IllegalStateException("Model not loaded"))
                return
            }

            val previousGeneration = generationJob
            previousGeneration?.cancel()

            generationJob = CoroutineScope(Dispatchers.Default).launch {
                try {
                    previousGeneration?.cancelAndJoin()
                    isGenerating = true
                    val fullResponse = StringBuilder()
                    var lastDisplayed = ""
                    var lastFlushNanos = System.nanoTime()

                    val stopSequences = listOf(
                        "<|im_end|>",
                        "<|eot_id|>",
                        "<|endoftext|>",
                        "<|im_start|>",
                    )
                    val longestStopSequence = stopSequences.maxOf { it.length }
                    var shouldStop = false

                    suspend fun flushPending(final: Boolean) {
                        val displayResponse = cleanModelOutput(fullResponse.toString(), isFinal = final)
                        val delta = if (displayResponse.length > lastDisplayed.length) {
                            displayResponse.substring(lastDisplayed.length)
                        } else ""
                        lastDisplayed = displayResponse
                        if (delta.isNotEmpty()) {
                            withContext(Dispatchers.Main) { onToken(delta) }
                        }
                        lastFlushNanos = System.nanoTime()
                    }

                    val duration = measureTime {
                        instance.getResponseAsFlow(query)
                            .takeWhile { !shouldStop }
                            .collect { piece ->
                                val previousLength = fullResponse.length
                                fullResponse.append(piece)
                                val searchFrom = (previousLength - longestStopSequence + 1).coerceAtLeast(0)
                                val stopIdx = stopSequences.mapNotNull { seq ->
                                    fullResponse.indexOf(seq, searchFrom).takeIf { it >= 0 }
                                }.minOrNull()
                                if (stopIdx != null) {
                                    fullResponse.setLength(stopIdx)
                                    shouldStop = true
                                    return@collect
                                }

                                // Batch UI updates to ~30 Hz instead of switching to Main per token.
                                val now = System.nanoTime()
                                val unflushedChars = fullResponse.length - lastDisplayed.length
                                if (now - lastFlushNanos >= 33_000_000L || unflushedChars >= 64) {
                                    flushPending(final = false)
                                }
                            }
                    }

                    flushPending(final = true)
                    val responseText = fullResponse.toString()
                    val finalResponse = cleanModelOutput(responseText, isFinal = true).ifBlank {
                        if (responseText.isNotBlank()) "(No visible content produced)" else "(Empty response)"
                    }

                    withContext(Dispatchers.Main) {
                        isGenerating = false
                        onComplete(
                            GenerationResult(
                                response = finalResponse,
                                tokensPerSecond = instance.getResponseGenerationSpeed(),
                                durationSeconds = duration.inWholeSeconds.toInt(),
                                contextLengthUsed = instance.getContextLengthUsed(),
                                promptPrefillTokensPerSecond = instance.getPromptProcessingSpeed(),
                            )
                        )
                    }
                } catch (e: CancellationException) {
                    isGenerating = false
                    withContext(Dispatchers.Main) { onCancelled() }
                } catch (e: Exception) {
                    isGenerating = false
                    withContext(Dispatchers.Main) { onError(e) }
                }
            }
        }
    }

    private fun cleanModelOutput(raw: String, isFinal: Boolean): String {
        var cleaned = raw
            // ChatML tokens (Qwen, Mistral, etc.)
            .replace(Regex("<\\|im_start\\|>(system|user|assistant)\\n?", RegexOption.IGNORE_CASE), "")
            .replace("<|im_end|>", "")
            .replace("<|endoftext|>", "")
            .replace("<|eot_id|>", "")
            // Thinking blocks
            .replace(Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("<think>.*", RegexOption.DOT_MATCHES_ALL), "")
            // Gemma turn tokens
            .replace(Regex("<start_of_turn>.*?\\n", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<end_of_turn>", RegexOption.IGNORE_CASE), "")
            // Misc
            .replace(Regex("<turn\\|.*?\\|>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<\\|turn_end\\|>", RegexOption.IGNORE_CASE), "")
            .replace("System instruction:", "")

        if (isFinal) {
            cleaned = cleaned.replace(Regex("<.*$", RegexOption.IGNORE_CASE), "")
        }

        return cleaned.trim()
    }

    fun setConversationState(sessionId: String?, messages: List<Pair<String, String>>) {
        if (isModelLoaded.get()) instance.setConversationState(sessionId, messages)
    }

    fun stopGeneration() {
        stateLock.withLock {
            generationJob?.cancel()
            isGenerating = false
        }
    }

    fun canClearPersistentCache(): Boolean =
        generationJob?.isActive != true && loadJob?.isActive != true

    fun clearPersistentCache(sessionId: String) {
        stateLock.withLock {
            check(canClearPersistentCache()) {
                "Stop GGUF generation before deleting its KV cache."
            }
            if (isModelLoaded.get()) instance.clearPersistentCache(sessionId)
        }
    }

    fun clearAllPersistentCache() {
        stateLock.withLock {
            check(canClearPersistentCache()) {
                "Stop GGUF generation before clearing its KV cache."
            }
            if (isModelLoaded.get()) instance.clearAllPersistentCache()
        }
    }

    fun benchModel(pp: Int = 512, tg: Int = 128, pl: Int = 1, nr: Int = 3): String {
        return if (isModelLoaded.get()) {
            instance.benchModel(pp, tg, pl, nr)
        } else {
            "Model not loaded"
        }
    }

    fun isReady(): Boolean = isModelLoaded.get() && !isGenerating
}
