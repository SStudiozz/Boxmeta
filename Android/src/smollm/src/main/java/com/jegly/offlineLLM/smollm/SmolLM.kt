package com.jegly.offlineLLM.smollm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

class SmolLM {
    companion object {
        // ggml performs runtime CPU-feature dispatch, including KleidiAI kernels.
        // One portable JNI bridge is sufficient for all Android ABIs.
        init {
            System.loadLibrary("smollm")
        }
    }

    @Volatile private var nativePtr = 0L
    @Volatile private var lastGenerationLimitReached = false
    private var cacheSessionId: String? = null
    private var cacheNamespace: String? = null

    data class InferenceParams(
        val minP: Float = 0.1f,
        val temperature: Float = 0.7f,
        val topP: Float = 0.9f,
        val topK: Int = 40,
        val repeatPenalty: Float = 1.1f,
        val storeChats: Boolean = true,
        val contextSize: Long? = null,
        val maxBatchSize: Int = 256,
        // Negative values request all available layers in llama.cpp.
        val numGpuLayers: Int = -1,
        val chatTemplate: String? = null,
        val numThreads: Int = 2,
        val numThreadsBatch: Int = 6,
        val useMmap: Boolean = true,
        val useMlock: Boolean = false,
        val useQ8KvCache: Boolean = false,
        val cacheDirectory: String? = null,
        val persistentCacheNamespace: String? = null,
    )

    object DefaultParams {
        const val CONTEXT_SIZE: Long = 2048L
        const val CHAT_TEMPLATE: String =
            "{% for message in messages %}{% if loop.first and messages[0]['role'] != 'system' %}{{ '<|im_start|>system You are a helpful AI assistant.<|im_end|> ' }}{% endif %}{{'<|im_start|>' + message['role'] + ' ' + message['content'] + '<|im_end|>' + ' '}}{% endfor %}{% if add_generation_prompt %}{{ '<|im_start|>assistant ' }}{% endif %}"
    }

    suspend fun load(modelPath: String, params: InferenceParams = InferenceParams()) {
        var loadedPointer = 0L
        try {
            withContext(Dispatchers.IO) {
                if (nativePtr != 0L) {
                    close(nativePtr)
                    nativePtr = 0L
                }
                val ggufReader = GGUFReader()
                ggufReader.load(modelPath)
                val modelContextSize = ggufReader.getContextSize() ?: DefaultParams.CONTEXT_SIZE
                val modelChatTemplate = ggufReader.getChatTemplate() ?: DefaultParams.CHAT_TEMPLATE
                cacheNamespace = params.persistentCacheNamespace
                loadedPointer = loadModel(
                    modelPath,
                    params.minP,
                    params.temperature,
                    params.topP,
                    params.topK,
                    params.repeatPenalty,
                    params.storeChats,
                    params.contextSize ?: modelContextSize,
                    params.maxBatchSize,
                    params.numGpuLayers,
                    params.chatTemplate ?: modelChatTemplate,
                    params.numThreads,
                    params.numThreadsBatch,
                    params.useMmap,
                    params.useMlock,
                    params.useQ8KvCache,
                    params.cacheDirectory ?: "",
                )
                check(loadedPointer != 0L) { "Native llama.cpp returned an empty model handle" }
            }
            nativePtr = loadedPointer
        } catch (cancelled: CancellationException) {
            if (loadedPointer != 0L) runCatching { close(loadedPointer) }
            throw cancelled
        }
    }

    /**
     * Generic method to add a message with a specific role.
     * Essential for models like Gemma that use "model" instead of "assistant".
     */
    fun addChatMessage(role: String, message: String) {
        verifyHandle()
        addChatMessage(nativePtr, message, role)
    }

    fun setConversationState(sessionId: String?, messages: List<Pair<String, String>>) {
        verifyHandle()
        cacheSessionId = sessionId?.takeIf { it.isNotBlank() }?.let { id ->
            cacheNamespace?.takeIf { it.isNotBlank() }?.let { namespace -> "${namespace}_$id" } ?: id
        }
        nativeSetConversationState(
            nativePtr,
            cacheSessionId ?: "",
            messages.map { it.first }.toTypedArray(),
            messages.map { it.second }.toTypedArray(),
        )
    }

    fun addUserMessage(message: String) {
        addChatMessage("user", message)
    }

    fun addSystemPrompt(prompt: String) {
        addChatMessage("system", prompt)
    }

    fun addAssistantMessage(message: String) {
        addChatMessage("assistant", message)
    }

    fun getResponseGenerationSpeed(): Float {
        verifyHandle()
        return getResponseGenerationSpeed(nativePtr)
    }

    fun getPromptProcessingSpeed(): Float {
        verifyHandle()
        return getPromptProcessingSpeed(nativePtr)
    }

    fun getContextLengthUsed(): Int {
        verifyHandle()
        return getContextSizeUsed(nativePtr)
    }

    fun getResponseTokenCount(): Int {
        verifyHandle()
        return getResponseTokenCount(nativePtr)
    }

    fun didReachGenerationLimit(): Boolean = lastGenerationLimitReached

    fun getResponseAsFlow(query: String, maxNewTokens: Int = 4096): Flow<String> = flow {
        verifyHandle()
        require(maxNewTokens in 1..4096) { "Maximum new tokens must be between 1 and 4096" }
        lastGenerationLimitReached = false
        var started = false
        try {
            startCompletion(nativePtr, query, maxNewTokens)
            started = true
            var piece = completionBatch(nativePtr, 4)
            while (piece != "[EOG]" && piece != "[LIMIT]") {
                if (piece.isNotEmpty()) emit(piece)
                piece = completionBatch(nativePtr, 4)
            }
            lastGenerationLimitReached = piece == "[LIMIT]"
        } finally {
            if (started && nativePtr != 0L) stopCompletion(nativePtr)
        }
    }

    fun getResponse(query: String, maxNewTokens: Int = 4096): String {
        verifyHandle()
        require(maxNewTokens in 1..4096) { "Maximum new tokens must be between 1 and 4096" }
        lastGenerationLimitReached = false
        val response = StringBuilder()
        var started = false
        try {
            startCompletion(nativePtr, query, maxNewTokens)
            started = true
            var piece = completionBatch(nativePtr, 4)
            while (piece != "[EOG]" && piece != "[LIMIT]") {
                response.append(piece)
                piece = completionBatch(nativePtr, 4)
            }
            lastGenerationLimitReached = piece == "[LIMIT]"
        } finally {
            if (started && nativePtr != 0L) stopCompletion(nativePtr)
        }
        return response.toString()
    }

    fun clearPersistentCache(sessionId: String) {
        verifyHandle()
        val scopedId = cacheNamespace?.let { namespace -> namespace + "_" + sessionId } ?: sessionId
        nativeClearPersistentCache(nativePtr, scopedId)
    }

    fun clearAllPersistentCache() {
        verifyHandle()
        nativeClearAllPersistentCache(nativePtr)
    }

    fun benchModel(pp: Int, tg: Int, pl: Int, nr: Int): String {
        verifyHandle()
        return benchModel(nativePtr, pp, tg, pl, nr)
    }

    fun close() {
        if (nativePtr != 0L) {
            close(nativePtr)
            nativePtr = 0L
        }
        cacheSessionId = null
        cacheNamespace = null
    }

    fun isLoaded(): Boolean = nativePtr != 0L

    private fun verifyHandle() {
        check(nativePtr != 0L) { "Model is not loaded. Call SmolLM.load() first." }
    }

    private external fun loadModel(
        modelPath: String, minP: Float, temperature: Float, topP: Float, topK: Int,
        repeatPenalty: Float, storeChats: Boolean, contextSize: Long, maxBatchSize: Int,
        nGpuLayers: Int, chatTemplate: String, nThreads: Int, nThreadsBatch: Int,
        useMmap: Boolean, useMlock: Boolean, useQ8KvCache: Boolean, cacheDirectory: String
    ): Long

    private external fun addChatMessage(modelPtr: Long, message: String, role: String)
    private external fun nativeSetConversationState(
        modelPtr: Long, sessionId: String, roles: Array<String>, contents: Array<String>
    )
    private external fun nativeClearPersistentCache(modelPtr: Long, sessionId: String)
    private external fun nativeClearAllPersistentCache(modelPtr: Long)
    private external fun getResponseGenerationSpeed(modelPtr: Long): Float
    private external fun getPromptProcessingSpeed(modelPtr: Long): Float
    private external fun getContextSizeUsed(modelPtr: Long): Int
    private external fun getResponseTokenCount(modelPtr: Long): Int
    private external fun close(modelPtr: Long)
    private external fun startCompletion(modelPtr: Long, prompt: String, maxNewTokens: Int)
    private external fun completionBatch(modelPtr: Long, maxTokens: Int): String
    private external fun completionLoop(modelPtr: Long): String
    private external fun stopCompletion(modelPtr: Long)
    private external fun benchModel(modelPtr: Long, pp: Int, tg: Int, pl: Int, nr: Int): String
}
