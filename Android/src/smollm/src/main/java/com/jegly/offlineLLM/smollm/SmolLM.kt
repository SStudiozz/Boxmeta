package com.jegly.offlineLLM.smollm

import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

class SmolLM {
    companion object {
        private const val TAG = "SmolLM"

        init {
            val cpuFeatures = getCPUFeatures()
            val hasFp16 = cpuFeatures.contains("fp16") || cpuFeatures.contains("fphp")
            val hasDotProd = cpuFeatures.contains("dotprod") || cpuFeatures.contains("asimddp")
            val hasSve = cpuFeatures.contains("sve")
            val hasI8mm = cpuFeatures.contains("i8mm")
            val isAtLeastArmV82 =
                cpuFeatures.contains("asimd") &&
                    cpuFeatures.contains("crc32") &&
                    cpuFeatures.contains("aes")
            val isAtLeastArmV84 = cpuFeatures.contains("dcpop") && cpuFeatures.contains("uscat")

            val isEmulated =
                (Build.HARDWARE.contains("goldfish") || Build.HARDWARE.contains("ranchu"))

            if (!isEmulated) {
                if (supportsArm64V8a()) {
                    if (isAtLeastArmV84 && hasSve && hasI8mm && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_4_fp16_dotprod_i8mm_sve")
                    } else if (isAtLeastArmV84 && hasSve && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_4_fp16_dotprod_sve")
                    } else if (isAtLeastArmV84 && hasI8mm && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_4_fp16_dotprod_i8mm")
                    } else if (isAtLeastArmV84 && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_4_fp16_dotprod")
                    } else if (isAtLeastArmV82 && hasFp16 && hasDotProd) {
                        System.loadLibrary("smollm_v8_2_fp16_dotprod")
                    } else if (isAtLeastArmV82 && hasFp16) {
                        System.loadLibrary("smollm_v8_2_fp16")
                    } else {
                        System.loadLibrary("smollm_v8")
                    }
                } else {
                    System.loadLibrary("smollm")
                }
            } else {
                System.loadLibrary("smollm")
            }
        }

        private fun getCPUFeatures(): String {
            return try {
                File("/proc/cpuinfo").readText()
                    .substringAfter("Features").substringAfter(":").substringBefore("\n").trim()
            } catch (e: FileNotFoundException) {
                ""
            }
        }

        private fun supportsArm64V8a(): Boolean = Build.SUPPORTED_ABIS[0] == "arm64-v8a"
    }

    private var nativePtr = 0L
    private var cacheSessionId: String? = null
    private var cacheNamespace: String? = null
    private var cacheWorkingDirectory: File? = null
    private var cachePersistentDirectory: File? = null

    data class InferenceParams(
        val minP: Float = 0.1f,
        val temperature: Float = 0.7f,
        val topP: Float = 0.9f,
        val topK: Int = 40,
        val repeatPenalty: Float = 1.1f,
        val storeChats: Boolean = true,
        val contextSize: Long? = null,
        val maxBatchSize: Int = 512,
        val chatTemplate: String? = null,
        val numThreads: Int = 4,
        val useMmap: Boolean = true,
        val useMlock: Boolean = false,
        val cacheDirectory: String? = null,
        val persistentCacheDirectory: String? = null,
        val persistentCacheNamespace: String? = null,
    )

    object DefaultParams {
        const val CONTEXT_SIZE: Long = 2048L
        const val CHAT_TEMPLATE: String =
            "{% for message in messages %}{% if loop.first and messages[0]['role'] != 'system' %}{{ '<|im_start|>system You are a helpful AI assistant.<|im_end|> ' }}{% endif %}{{'<|im_start|>' + message['role'] + ' ' + message['content'] + '<|im_end|>' + ' '}}{% endfor %}{% if add_generation_prompt %}{{ '<|im_start|>assistant ' }}{% endif %}"
    }

    suspend fun load(modelPath: String, params: InferenceParams = InferenceParams()) =
        withContext(Dispatchers.IO) {
            val ggufReader = GGUFReader()
            ggufReader.load(modelPath)
            val modelContextSize = ggufReader.getContextSize() ?: DefaultParams.CONTEXT_SIZE
            val modelChatTemplate = ggufReader.getChatTemplate() ?: DefaultParams.CHAT_TEMPLATE
            cacheWorkingDirectory = params.cacheDirectory?.let(::File)
            cachePersistentDirectory = params.persistentCacheDirectory?.let(::File)
            cacheNamespace = params.persistentCacheNamespace
            cacheWorkingDirectory?.let(EncryptedKvCacheStore::prepareWorkingDirectory)
            nativePtr = loadModel(
                modelPath,
                params.minP,
                params.temperature,
                params.topP,
                params.topK,
                params.repeatPenalty,
                params.storeChats,
                params.contextSize ?: modelContextSize,
                params.maxBatchSize,
                params.chatTemplate ?: modelChatTemplate,
                params.numThreads,
                params.useMmap,
                params.useMlock,
                params.cacheDirectory ?: "",
            )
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

    fun getResponseAsFlow(query: String): Flow<String> = flow {
        verifyHandle()
        val sessionId = cacheSessionId
        if (sessionId != null) {
            EncryptedKvCacheStore.restore(sessionId, cachePersistentDirectory, cacheWorkingDirectory)
        }
        var started = false
        try {
            startCompletion(nativePtr, query)
            started = true
            var piece = completionLoop(nativePtr)
            while (piece != "[EOG]") {
                emit(piece)
                piece = completionLoop(nativePtr)
            }
        } finally {
            try {
                if (started && nativePtr != 0L) stopCompletion(nativePtr)
            } finally {
                if (sessionId != null) {
                    EncryptedKvCacheStore.persist(sessionId, cachePersistentDirectory, cacheWorkingDirectory)
                }
            }
        }
    }

    fun getResponse(query: String): String {
        verifyHandle()
        val sessionId = cacheSessionId
        if (sessionId != null) {
            EncryptedKvCacheStore.restore(sessionId, cachePersistentDirectory, cacheWorkingDirectory)
        }
        var started = false
        val response = StringBuilder()
        try {
            startCompletion(nativePtr, query)
            started = true
            var piece = completionLoop(nativePtr)
            while (piece != "[EOG]") {
                response.append(piece)
                piece = completionLoop(nativePtr)
            }
        } finally {
            try {
                if (started && nativePtr != 0L) stopCompletion(nativePtr)
            } finally {
                if (sessionId != null) {
                    EncryptedKvCacheStore.persist(sessionId, cachePersistentDirectory, cacheWorkingDirectory)
                }
            }
        }
        return response.toString()
    }

    fun clearPersistentCache(sessionId: String) {
        verifyHandle()
        nativeClearPersistentCache(nativePtr, sessionId)
        EncryptedKvCacheStore.clear(sessionId, cachePersistentDirectory, cacheWorkingDirectory)
    }

    fun clearAllPersistentCache() {
        verifyHandle()
        nativeClearAllPersistentCache(nativePtr)
        EncryptedKvCacheStore.clearAll(cachePersistentDirectory, cacheWorkingDirectory)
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
        EncryptedKvCacheStore.clearAll(null, cacheWorkingDirectory)
        cacheSessionId = null
        cacheWorkingDirectory = null
        cachePersistentDirectory = null
    }

    fun isLoaded(): Boolean = nativePtr != 0L

    private fun verifyHandle() {
        check(nativePtr != 0L) { "Model is not loaded. Call SmolLM.load() first." }
    }

    private external fun loadModel(
        modelPath: String, minP: Float, temperature: Float, topP: Float, topK: Int,
        repeatPenalty: Float, storeChats: Boolean, contextSize: Long, maxBatchSize: Int,
        chatTemplate: String, nThreads: Int, useMmap: Boolean, useMlock: Boolean,
        cacheDirectory: String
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
    private external fun close(modelPtr: Long)
    private external fun startCompletion(modelPtr: Long, prompt: String)
    private external fun completionLoop(modelPtr: Long): String
    private external fun stopCompletion(modelPtr: Long)
    private external fun benchModel(modelPtr: Long, pp: Int, tg: Int, pl: Int, nr: Int): String
}
