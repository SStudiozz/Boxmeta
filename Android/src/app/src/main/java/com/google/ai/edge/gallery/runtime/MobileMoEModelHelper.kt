package com.google.ai.edge.gallery.runtime

import android.content.Context
import android.os.Build
import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DEFAULT_MAX_TOKEN
import com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE
import com.google.ai.edge.gallery.data.Model
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
                require(
                    android.os.Process.is64Bit() && Build.SUPPORTED_ABIS.contains("arm64-v8a")
                ) {
                    "MobileMoE PTE models currently require a 64-bit ARM64 Android app and device"
                }
                require(!supportImage && !supportAudio) {
                    "MobileMoE currently supports text-only input"
                }
                require(tools.isEmpty()) {
                    "MobileMoE does not support tool calling; use AI Chat or Prompt Lab"
                }
                val engine = withContext(Dispatchers.IO) {
                    val modelPath = model.getPath(context)
                    val tokenizerDirectory = MobileMoEEngine.validateFiles(modelPath)
                    val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                    MobileMoEEngine(modelPath, tokenizerDirectory, threads)
                }
                synchronized(engines) {
                    engines.remove(model.name)?.let { previous ->
                        previous.stop()
                        previous.close()
                    }
                    engines[model.name] = engine
                }
                model.instance = engine
                withContext(Dispatchers.Main) { onDone("") }
            } catch (error: Throwable) {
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
        (model.instance as? MobileMoEEngine)?.reset()
    }

    override fun cleanUp(model: Model, onDone: () -> Unit) {
        CoroutineScope(Dispatchers.IO).launch {
            synchronized(engines) {
                engines.remove(model.name)?.let { previous ->
                    previous.stop()
                    previous.close()
                }
            }
            model.instance = null
            withContext(Dispatchers.Main) { onDone() }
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
            try {
                val maxTokens = model.getIntConfigValue(
                    ConfigKeys.MAX_TOKENS, DEFAULT_MAX_TOKEN
                ).coerceIn(1, 4096)
                val temperature = model.getFloatConfigValue(
                    ConfigKeys.TEMPERATURE, DEFAULT_TEMPERATURE
                ).coerceIn(0f, 1f)

                withContext(Dispatchers.IO) {
                    engine.generate(input, maxTokens, temperature) { piece ->
                        resultListener(piece.replace("<|eot|>", ""), false, null)
                    }
                }
                resultListener("", true, null)
                cleanUpListener()
            } catch (error: Throwable) {
                Log.e(TAG, "MobileMoE inference failed", error)
                onError(error.message ?: "MobileMoE inference failed")
                cleanUpListener()
            }
        }
    }
}
