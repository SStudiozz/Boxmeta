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
                ).coerceIn(1, minOf(4, availableThreads))
                val previous = synchronized(engines) { engines.remove(model.name) }
                previous?.let {
                    withContext(Dispatchers.IO) {
                        it.stop()
                        it.close()
                    }
                }
                val engine = withContext(Dispatchers.IO) {
                    val modelPath = model.getPath(context)
                    val tokenizerDirectory = MobileMoEEngine.validateFiles(modelPath)
                    MobileMoEEngine(modelPath, tokenizerDirectory, configuredThreads, systemPrompt)
                }
                synchronized(engines) { engines[model.name] = engine }
                model.instance = engine
                withContext(Dispatchers.Main) { onDone("") }
            } catch (error: Throwable) {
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
        CoroutineScope(Dispatchers.IO).launch {
            try {
                engine.stop()
                engine.reset(updatedSystemPrompt)
            } catch (error: Throwable) {
                Log.e(TAG, "MobileMoE conversation reset failed", error)
            }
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
                model.instance = null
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
                    val visiblePiece = piece.replace("<|eot|>", "")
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

                withContext(Dispatchers.IO) {
                    engine.generate(input, maxTokens, temperature) { piece ->
                        synchronized(pendingTextLock) { pendingText.append(piece) }
                        outputSignal.trySend(Unit)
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
                tokenChannel.close()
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
