package com.google.ai.edge.gallery.runtime

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE
import com.google.ai.edge.gallery.data.DEFAULT_TOPK
import com.google.ai.edge.gallery.data.DEFAULT_TOPP
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.engine.LlamaCppEngine
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ToolProvider
import com.jegly.offlineLLM.smollm.SmolLM
import kotlinx.coroutines.CoroutineScope

private const val TAG = "BoxLlamaCppModelHelper"

/**
 * Box: LlmModelHelper implementation backed by llama.cpp for GGUF models.
 * Routes through the smollm JNI bridge.
 */
object LlamaCppModelHelper : LlmModelHelper {

    // Indexed by model name
    private val engines = ConcurrentHashMap<String, LlamaCppEngine>()

    fun clearCacheEntry(context: Context, entryKey: String): Boolean {
        val fileName = entryKey.substringAfterLast('/')
        if (!fileName.endsWith(".state")) return false
        val scopedSessionId = fileName.removeSuffix(".state")
        val separator = scopedSessionId.indexOf('_')
        if (separator != 64 || separator == scopedSessionId.lastIndex) return false
        val modelKey = scopedSessionId.substring(0, separator)
        val conversationId = scopedSessionId.substring(separator + 1)
        val matchingEngines = engines.filterKeys {
            kvCacheModelDirectoryName(it) == modelKey
        }.values
        if (matchingEngines.any { !it.canClearPersistentCache() }) return false
        matchingEngines.forEach { it.clearPersistentCache(conversationId) }
        val deletedFromDisk = KvCacheManager.delete(context, entryKey)
        return deletedFromDisk || matchingEngines.isNotEmpty()
    }

    fun clearAllPersistentCache(context: Context): Boolean {
        if (engines.values.any { !it.canClearPersistentCache() }) return false
        engines.values.forEach { it.clearAllPersistentCache() }
        return KvCacheManager.clearAll(context)
    }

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
        val topK = model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
        val topP = model.getFloatConfigValue(key = ConfigKeys.TOPP, defaultValue = DEFAULT_TOPP)
        val temperature = model.getFloatConfigValue(
            key = ConfigKeys.TEMPERATURE, defaultValue = DEFAULT_TEMPERATURE
        )
        val runtimeSettings = GgufRuntimeSettingsStore.read(context)
        val maxBatchSize = runtimeSettings.maxBatchSize.coerceIn(32, 4096)
        val accelerator = model.getStringConfigValue(
            key = ConfigKeys.ACCELERATOR,
            defaultValue = Accelerator.GPU.label,
        )
        // CPU explicitly disables offloading. GPU uses the advanced Vulkan layer setting.
        // UI sentinel 99 maps to llama.cpp's -1 ("all available model layers").
        val gpuLayerSetting =
            if (accelerator == Accelerator.CPU.label) {
                0
            } else {
                // A legacy value of 0 came from the old CPU/GPU quick toggle. If GPU is
                // explicitly selected now, request all layers rather than silently using CPU.
                runtimeSettings.gpuLayers.takeIf { it > 0 }?.coerceIn(1, 99) ?: 99
            }
        val numGpuLayers = if (gpuLayerSetting == 99) -1 else gpuLayerSetting
        Log.i(TAG, "Accelerator=$accelerator, llama.cpp GPU layers=$numGpuLayers")
        val availableThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val numThreads = runtimeSettings.cpuThreads.coerceIn(1, availableThreads)
        val numThreadsBatch = runtimeSettings.cpuThreadsBatch.coerceIn(1, availableThreads)

        val modelPath = model.getPath(context = context)
        val cacheEnabled = KvCacheManager.isEnabled(context)
        val modelCacheKey = kvCacheModelDirectoryName(model.name)
        val persistentCacheDirectory = KvCacheManager.directory(context)
        Log.d(TAG, "Initializing llama.cpp engine for: $modelPath")

        val engine = LlamaCppEngine()

        val params = SmolLM.InferenceParams(
            temperature = temperature,
            topP = topP,
            topK = topK,
            contextSize = runtimeSettings.contextSize.takeIf { it > 0 }?.toLong(),
            maxBatchSize = maxBatchSize,
            numGpuLayers = numGpuLayers,
            numThreads = numThreads,
            numThreadsBatch = numThreadsBatch,
            useMmap = runtimeSettings.useMmap,
            useMlock = runtimeSettings.useMlock,
            useQ8KvCache = runtimeSettings.useQ8KvCache,
            cacheDirectory = if (cacheEnabled) persistentCacheDirectory.absolutePath else null,
            persistentCacheNamespace = modelCacheKey,
        )

        val startLoad = {
            engines[model.name] = engine
            engine.loadModel(
                modelPath = modelPath,
                params = params,
                onSuccess = {
                    model.instance = engine
                    onDone("")
                },
                onError = { e ->
                    Log.e(TAG, "Failed to load GGUF model", e)
                    engines.remove(model.name, engine)
                    onDone(e.message ?: "Failed to load GGUF model")
                }
            )
        }
        val previousEngine = engines.remove(model.name)
        if (previousEngine == null) {
            startLoad()
        } else {
            // Do not wipe a previous engine's staging directory while native work is active.
            previousEngine.unloadModel(onComplete = startLoad)
        }
    }

    override fun resetConversation(
        model: Model,
        supportImage: Boolean,
        supportAudio: Boolean,
        systemInstruction: Contents?,
        tools: List<ToolProvider>,
        enableConversationConstrainedDecoding: Boolean,
    ) {
        val engine = engines[model.name] ?: return
        val modelPath = engine.lastModelPath ?: return

        Log.d(TAG, "Resetting conversation for ${model.name} (keeping model loaded)")

        engine.resetConversation(
            modelPath = modelPath,
            params = engine.lastLoadParams ?: SmolLM.InferenceParams(),
            systemPrompt = engine.lastSystemPrompt,
            onSuccess = {
                // Update model instance reference
                model.instance = engine
                Log.d(TAG, "Conversation reset complete for ${model.name}")
            },
            onError = { e ->
                Log.e(TAG, "Failed to reset conversation for ${model.name}", e)
            },
        )
    }

    override fun cleanUp(model: Model, onDone: () -> Unit) {
        val engine = engines.remove(model.name)
        if (engine == null) {
            model.instance = null
            onDone()
            return
        }
        engine.unloadModel {
            model.instance = null
            Log.d(TAG, "Clean up done for ${model.name}")
            onDone()
        }
    }

    override fun stopResponse(model: Model) {
        val engine = engines[model.name]
        engine?.stopGeneration()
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
        val engine = engines[model.name]
        if (engine == null || !engine.isModelLoaded.get()) {
            onError("llama.cpp engine not initialized for ${model.name}")
            return
        }

        // Rebuild the prompt history from the selected chat and select its KV snapshot.
        try {
            val sessionId = extraContext?.get("kv_cache_session_id")
            val historyJson = extraContext?.get("kv_cache_history")
            val history = mutableListOf<Pair<String, String>>()
            if (!historyJson.isNullOrBlank()) {
                val array = JSONArray(historyJson)
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    history.add(item.getString("role") to item.getString("content"))
                }
            }
            engine.setConversationState(sessionId, history)
        } catch (exception: Exception) {
            onError("Unable to prepare persistent KV cache: " + (exception.message ?: "invalid history"))
            return
        }

        // Note: llama.cpp text-only — images/audio not supported in this path
        if (images.isNotEmpty()) {
            Log.w(TAG, "Image input not supported with llama.cpp engine, ignoring ${images.size} images")
        }

        val maxOutputTokens = model.getIntConfigValue(
            ConfigKeys.MAX_TOKENS, model.llmMaxToken
        ).coerceIn(1, 4096)

        engine.generateResponse(
            query = input,
            maxNewTokens = maxOutputTokens,
            continuationTokens = 15,
            onToken = { partialResponse ->
                resultListener(partialResponse, false, null)
            },
            onComplete = { result ->
                Log.i(
                    TAG,
                    "GGUF speed: prefill %.2f tok/s, decode %.2f tok/s, outputTokens=%d, continuation=%s, capped=%s".format(
                        result.promptPrefillTokensPerSecond,
                        result.tokensPerSecond,
                        result.generatedTokens,
                        result.continuationAttempted,
                        result.tokenLimitReached,
                    )
                )
                resultListener("", true, null)
            },
            onCancelled = {
                resultListener("", true, null)
            },
            onError = { e ->
                Log.e(TAG, "Inference error", e)
                onError(e.message ?: "Inference error")
            }
        )
    }
}


/** Stable per-model cache namespace; never use a raw filename as a directory path. */
internal fun kvCacheModelDirectoryName(modelName: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(modelName.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

