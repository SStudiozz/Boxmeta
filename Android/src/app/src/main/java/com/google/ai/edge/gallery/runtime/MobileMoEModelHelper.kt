package com.google.ai.edge.gallery.runtime

import android.content.Context
import android.os.Build
import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DEFAULT_MAX_TOKEN
import com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import com.google.ai.edge.gallery.data.Model
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "BoxMobileMoEModelHelper"

/** ExecuTorch 1.6.0 runtime for MobileMoE's PTE + Hugging Face tokenizer bundle. */
object MobileMoEModelHelper : LlmModelHelper {
    private val engines = mutableMapOf<String, MobileMoEEngine>()

    override fun initialize(
        context: Context,
        model: Model,
        supportImage: Boolean,
        supportAudio: Boolean,
        onDone: (String) -> Unit,
        systemInstruction: com.google.ai.edge.litertlm.Contents?,
        tools: List<com.google.ai.edge.litertlm.ToolProvider>,
        enableConversationConstrainedDecoding: Boolean,
        coroutineScope: CoroutineScope?,
    ) {
        val scope = coroutineScope ?: CoroutineScope(Dispatchers.IO)
        scope.launch {
            var candidate: MobileMoEEngine? = null
            try {
                require(android.os.Process.is64Bit() && Build.SUPPORTED_ABIS.contains("arm64-v8a")) {
                    "MobileMoE PTE models currently require a 64-bit ARM64 Android app and device"
                }
                require(!supportImage && !supportAudio) {
                    "MobileMoE currently supports text-only input"
                }
                require(tools.isEmpty()) {
                    "MobileMoE does not support tool calling; use AI Chat or Prompt Lab"
                }
                val systemPrompt = extractTextSystemInstruction(systemInstruction)
                val availableThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
                val configuredThreads = model.getIntConfigValue(
                    ConfigKeys.CPU_THREADS, CpuThreadDefaults.performanceThreads()
                ).coerceIn(1, availableThreads)
                val previous = synchronized(engines) {
                    engines.remove(model.name).also { model.instance = null }
                }
                previous?.let {
                    withContext(NonCancellable + Dispatchers.IO) {
                        it.stop()
                        it.close()
                    }
                }
                val engine = withContext(Dispatchers.IO) {
                    val modelPath = model.getPath(context)
                    val tokenizerDirectory = MobileMoEEngine.validateFiles(modelPath)
                    val created = MobileMoEEngine(modelPath, tokenizerDirectory, configuredThreads, systemPrompt)
                    // Retain ownership before returning from withContext; cancellation while
                    // dispatching back must not orphan a native runner.
                    candidate = created
                    created
                }
                candidate = engine
                synchronized(engines) { engines[model.name] = engine }
                model.instance = engine
                withContext(Dispatchers.Main) { onDone("") }
            } catch (error: Throwable) {
                synchronized(engines) {
                    if (engines[model.name] === candidate) engines.remove(model.name)
                }
                if (model.instance === candidate) model.instance = null
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { candidate?.stop() }
                    runCatching { candidate?.close() }
                }
                if (error is CancellationException) throw error
                Log.e(TAG, "MobileMoE initialization failed", error)
                withContext(Dispatchers.Main) {
                    onDone(error.message ?: "MobileMoE initialization failed")
                }
            }
        }
    }

    override fun resetConversation(
        model: Model,
        supportImage: Boolean,
        supportAudio: Boolean,
        systemInstruction: com.google.ai.edge.litertlm.Contents?,
        tools: List<com.google.ai.edge.litertlm.ToolProvider>,
        enableConversationConstrainedDecoding: Boolean,
    ) {
        val updatedSystemPrompt = try {
            extractTextSystemInstruction(systemInstruction)
        } catch (error: IllegalArgumentException) {
            Log.e(TAG, "Unsupported MobileMoE system instruction", error)
            return
        }
        val engine = model.instance as? MobileMoEEngine ?: return
        try {
            engine.stop()
            engine.reset(updatedSystemPrompt)
        } catch (error: Throwable) {
            Log.e(TAG, "MobileMoE conversation reset failed", error)
        }
    }

    override fun cleanUp(model: Model, onDone: () -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            val engine = synchronized(engines) { engines.remove(model.name) }
            try {
                engine?.stop()
                engine?.close()
            } catch (error: Throwable) {
                Log.e(TAG, "MobileMoE cleanup failed", error)
            } finally {
                synchronized(engines) {
                    if (model.instance === engine) model.instance = null
                }
                withContext(Dispatchers.Main) { onDone() }
            }
        }
    }

    override fun stopResponse(model: Model) {
        (model.instance as? MobileMoEEngine)?.stop()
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
        val engine = model.instance as? MobileMoEEngine
        if (engine == null) {
            onError("MobileMoE runtime is not initialized")
            return
        }
        if (images.isNotEmpty() || audioClips.isNotEmpty()) {
            onError("MobileMoE currently supports text-only input")
            return
        }

        engine.beginGeneration()
        val scope = coroutineScope ?: CoroutineScope(Dispatchers.IO)
        scope.launch {
            val pendingText = StringBuilder()
            val pendingTextLock = Any()
            // A conflated signal wakes the consumer; text stays in one accumulator,
            // so the producer cannot build an unbounded queue of tiny token strings.
            val outputSignal = Channel<Unit>(Channel.CONFLATED)
            val tokenConsumer = scope.launch(Dispatchers.Main.immediate) {
                for (ignored in outputSignal) {
                    val piece = synchronized(pendingTextLock) {
                        pendingText.toString().also { pendingText.setLength(0) }
                    }
                    val visiblePiece = piece
                        .replace("<|eot|>", "")
                        .replace("<|eot_id|>", "")
                        .replace("<|end_of_turn|>", "")
                        .replace("<|im_end|>", "")
                        .replace("<|endoftext|>", "")
                        .replace("<|eos|>", "")
                        .replace("<|eos_token|>", "")
                        .replace("</s>", "")
                    if (visiblePiece.isNotEmpty()) resultListener(visiblePiece, false, null)
                }
            }
            try {
                val maxTokens = model.getIntConfigValue(
                    ConfigKeys.MAX_TOKENS, DEFAULT_MAX_TOKEN
                ).coerceIn(1, 4096)
                val temperature = model.getFloatConfigValue(
                    ConfigKeys.TEMPERATURE, DEFAULT_TEMPERATURE
                ).coerceIn(0f, 1f)

                val firstPass = withContext(Dispatchers.IO) {
                    engine.generate(
                        input = input,
                        maxNewTokens = maxTokens,
                        temperature = temperature,
                        onToken = { piece ->
                            synchronized(pendingTextLock) { pendingText.append(piece) }
                            outputSignal.trySend(Unit)
                        },
                        sessionId = extraContext?.get("kv_cache_session_id"),
                        historyJson = extraContext?.get("kv_cache_history"),
                        sessionSystemInstruction = extraContext?.get("kv_cache_system_prompt"),
                    )
                }
                if (firstPass == MobileMoEGenerationOutcome.TOKEN_LIMIT_REACHED) {
                    Log.i(TAG, "MobileMoE response reached its token limit; granting 15 continuation tokens")
                    try {
                        withContext(Dispatchers.IO) {
                            engine.generate(
                                "Continue the previous answer exactly where it stopped. Do not repeat earlier text or add an introduction. Finish the current thought.",
                                15,
                                temperature,
                                onToken = { piece ->
                                    synchronized(pendingTextLock) { pendingText.append(piece) }
                                    outputSignal.trySend(Unit)
                                },
                            )
                        }
                    } catch (continuationError: Throwable) {
                        if (continuationError is CancellationException) throw continuationError
                        Log.w(TAG, "The 15-token continuation could not run; keeping the existing response", continuationError)
                    }
                }
                outputSignal.trySend(Unit)
                outputSignal.close()
                tokenConsumer.join()
                withContext(Dispatchers.Main.immediate) {
                    resultListener("", true, null)
                }
            } catch (cancelled: CancellationException) {
                outputSignal.trySend(Unit)
                outputSignal.close()
                withContext(NonCancellable) { tokenConsumer.join() }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    resultListener("", true, null)
                }
            } catch (error: Throwable) {
                outputSignal.trySend(Unit)
                outputSignal.close()
                withContext(NonCancellable) { tokenConsumer.join() }
                Log.e(TAG, "MobileMoE inference failed", error)
                withContext(Dispatchers.Main.immediate) {
                    onError(error.message ?: "MobileMoE inference failed")
                }
            } finally {
                outputSignal.close()
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    cleanUpListener()
                }
            }
        }
    }
}


/** MobileMoE's current tokenizer/runner path accepts text-only system instructions. */
private fun extractTextSystemInstruction(contents: Contents?): String {
    if (contents == null) return ""
    require(contents.contents.all { it is Content.Text }) {
        "MobileMoE supports text-only system instructions"
    }
    return contents.contents.filterIsInstance<Content.Text>()
        .joinToString("\n") { it.text }
        .trim()
}
