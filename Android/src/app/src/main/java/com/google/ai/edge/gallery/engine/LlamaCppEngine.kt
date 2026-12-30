package com.google.ai.edge.gallery.engine

import com.jegly.offlineLLM.smollm.SmolLM
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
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
        val continuationAttempted: Boolean = false,
        val tokenLimitReached: Boolean = false,
        val generatedTokens: Int = 0,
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
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { instance.close() } }
                    isModelLoaded.set(false)
                    throw e
                } catch (e: Exception) {
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { instance.close() } }
                    isModelLoaded.set(false)
                    withContext(Dispatchers.Main) { onError(e) }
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
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { instance.close() } }
                    isModelLoaded.set(false)
                    throw e
                } catch (e: Exception) {
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { instance.close() } }
                    isModelLoaded.set(false)
                    withContext(Dispatchers.Main) { onError(e) }
                }
            }
        }
    }

    fun generateResponse(
        query: String,
        maxNewTokens: Int = 4096,
        continuationTokens: Int = 15,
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
                    val outputFilter = StreamingOutputFilter()
                    var consumedRawChars = 0
                    var lastFlushNanos = System.nanoTime()

                    val stopSequences = listOf(
                        "<|im_end|>",
                        "<|eot_id|>",
                        "<|eot|>",
                        "<|end_of_turn|>",
                        "<|endoftext|>",
                        "<|eos|>",
                        "</s>",
                        "<|im_start|>",
                    )
                    val longestStopSequence = stopSequences.maxOf { it.length }
                    var shouldStop = false
                    var continuationAttempted = false
                    var tokenLimitReached = false
                    var totalGeneratedTokens = 0
                    var totalDecodeSeconds = 0.0
                    var decodeTokensPerSecond = 0f
                    var prefillTokensPerSecond = 0f

                    suspend fun flushPending(final: Boolean) {
                        val chunk = if (consumedRawChars < fullResponse.length) {
                            fullResponse.substring(consumedRawChars)
                        } else ""
                        consumedRawChars = fullResponse.length
                        val delta = outputFilter.append(chunk, final)
                        if (delta.isNotEmpty()) {
                            withContext(Dispatchers.Main) { onToken(delta) }
                        }
                        lastFlushNanos = System.nanoTime()
                    }

                    suspend fun runGenerationPass(prompt: String, tokenBudget: Int) {
                        instance.getResponseAsFlow(prompt, tokenBudget)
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
                                val now = System.nanoTime()
                                val unflushedChars = fullResponse.length - consumedRawChars
                                if (now - lastFlushNanos >= 33_000_000L || unflushedChars >= 64) {
                                    flushPending(final = false)
                                }
                            }
                    }

                    val duration = measureTime {
                        runGenerationPass(query, maxNewTokens.coerceIn(1, 4096))
                        var passTokens = instance.getResponseTokenCount()
                        var passRate = instance.getResponseGenerationSpeed()
                        totalGeneratedTokens = passTokens
                        if (passTokens > 0 && passRate > 0f) {
                            totalDecodeSeconds += passTokens.toDouble() / passRate.toDouble()
                        }
                        prefillTokensPerSecond = instance.getPromptProcessingSpeed()

                        if (!shouldStop && instance.didReachGenerationLimit()) {
                            continuationAttempted = continuationTokens > 0
                            if (continuationAttempted) {
                                runGenerationPass(
                                    "Continue the previous answer exactly where it stopped. Do not repeat earlier text or add an introduction. Finish the current thought.",
                                    continuationTokens.coerceIn(1, 15),
                                )
                                tokenLimitReached = instance.didReachGenerationLimit()
                                passTokens = instance.getResponseTokenCount()
                                passRate = instance.getResponseGenerationSpeed()
                                totalGeneratedTokens += passTokens
                                if (passTokens > 0 && passRate > 0f) {
                                    totalDecodeSeconds += passTokens.toDouble() / passRate.toDouble()
                                }
                            } else {
                                tokenLimitReached = true
                            }
                        }
                        decodeTokensPerSecond = if (totalGeneratedTokens > 0 && totalDecodeSeconds > 0.0) {
                            (totalGeneratedTokens.toDouble() / totalDecodeSeconds).toFloat()
                        } else passRate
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
                                tokensPerSecond = decodeTokensPerSecond,
                                durationSeconds = duration.inWholeSeconds.toInt(),
                                contextLengthUsed = instance.getContextLengthUsed(),
                                promptPrefillTokensPerSecond = prefillTokensPerSecond,
                                continuationAttempted = continuationAttempted,
                                tokenLimitReached = tokenLimitReached,
                                generatedTokens = totalGeneratedTokens,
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


    /**
     * Incremental streaming filter. It only retains a possible partial control token
     * or the closing marker of a hidden thought block, instead of re-cleaning and
     * copying the complete response every 33 ms.
     */
    private class StreamingOutputFilter {
        private val pending = StringBuilder()
        private var insideThought = false

        private val removableTokens = listOf(
            "<|im_end|>", "<|endoftext|>", "<|eot_id|>", "<|eot|>", "<|eos|>",
            "</s>", "<|turn_end|>", "<end_of_turn>",
        )
        private val prefixTokens = removableTokens + listOf(
            "<think>", "</think>", "<start_of_turn>", "<|im_start|>", "<turn|>",
            "System instruction:",
        )

        fun append(chunk: String, isFinal: Boolean): String {
            pending.append(chunk)
            val visible = StringBuilder()

            while (pending.isNotEmpty()) {
                if (insideThought) {
                    val closeAt = pending.indexOf("</think>")
                    if (closeAt >= 0) {
                        pending.delete(0, closeAt + "</think>".length)
                        insideThought = false
                        continue
                    }
                    if (isFinal) {
                        pending.clear()
                    } else {
                        retainPossibleSuffix("</think>")
                    }
                    break
                }

                if (pending.startsWith("<think>")) {
                    pending.delete(0, "<think>".length)
                    insideThought = true
                    continue
                }

                if (pending.startsWith("<|im_start|>")) {
                    val tagLength = "<|im_start|>".length
                    val newline = pending.indexOf("\n")
                    if (newline < 0 && !isFinal) break
                    if (newline >= 0) {
                        val role = pending.substring(tagLength, newline).trim()
                        if (role in setOf("system", "user", "assistant", "tool")) {
                            pending.delete(0, newline + 1)
                        } else {
                            pending.delete(0, tagLength)
                        }
                    } else {
                        pending.delete(0, tagLength)
                    }
                    continue
                }

                if (pending.startsWith("<start_of_turn>")) {
                    val newline = pending.indexOf("\n")
                    if (newline < 0 && !isFinal) break
                    if (newline >= 0) pending.delete(0, newline + 1)
                    else pending.delete(0, "<start_of_turn>".length)
                    continue
                }

                if (pending.startsWith("<turn|")) {
                    val end = pending.indexOf("|>")
                    if (end < 0 && !isFinal) break
                    if (end >= 0) pending.delete(0, end + 2)
                    else pending.clear()
                    continue
                }

                val exactToken = removableTokens.firstOrNull { pending.startsWith(it) }
                if (exactToken != null) {
                    pending.delete(0, exactToken.length)
                    continue
                }

                if (pending.startsWith("System instruction:")) {
                    pending.delete(0, "System instruction:".length)
                    continue
                }

                val head = pending.toString()
                val partialPrefix = !isFinal && prefixTokens.any { it.startsWith(head) }
                if (partialPrefix) break
                if (pending[0] == '<' && pending.indexOf(">") < 0) {
                    if (isFinal) pending.clear()
                    break
                }

                visible.append(pending[0])
                pending.deleteCharAt(0)
            }

            if (isFinal && !insideThought && pending.isNotEmpty()) {
                if (pending[0] != '<' || pending.indexOf(">") >= 0) visible.append(pending)
                pending.clear()
            }
            return visible.toString()
        }

        private fun retainPossibleSuffix(token: String) {
            var keep = minOf(pending.length, token.length - 1)
            while (keep > 0) {
                if (pending.substring(pending.length - keep) == token.substring(0, keep)) break
                keep--
            }
            if (pending.length > keep) pending.delete(0, pending.length - keep)
        }
    }

    private fun cleanModelOutput(raw: String, isFinal: Boolean): String {
        var cleaned = raw
            // ChatML tokens (Qwen, Mistral, etc.)
            .replace(Regex("<\\|im_start\\|>(system|user|assistant)\\n?", RegexOption.IGNORE_CASE), "")
            .replace("<|im_end|>", "")
            .replace("<|endoftext|>", "")
            .replace("<|eot_id|>", "")
            .replace("<|eot|>", "")
            .replace("<|eos|>", "")
            .replace("</s>", "")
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
