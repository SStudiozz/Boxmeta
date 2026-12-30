package com.google.ai.edge.gallery.runtime

import java.io.File

/**
 * A loaded MobileMoE PTE model. ExecuTorch keeps the model and KV cache resident
 * between turns; only the incremental user turn is passed after the first turn.
 */
internal class MobileMoEEngine(
    modelPath: String,
    tokenizerDirectory: String,
    cpuThreads: Int,
    systemInstruction: String = "",
) {
    private val bridge = MobileMoEBridge()
    private val handleLock = Any()
    @Volatile private var handle: Long =
        bridge.nativeCreate(modelPath, tokenizerDirectory, cpuThreads)
    private var firstTurn = true
    private var systemPrompt: String = systemInstruction

    @Synchronized
    fun generate(
        input: String,
        maxNewTokens: Int,
        temperature: Float,
        onToken: (String) -> Unit,
    ): Boolean {
        val currentHandle = handle
        check(currentHandle != 0L) { "MobileMoE model is closed" }
        val prompt = MobileMoEChatPrompt.forUserMessage(input, firstTurn, systemPrompt)
        val status = bridge.nativeGenerate(
            currentHandle,
            prompt,
            maxNewTokens,
            temperature,
            MobileMoEBridge.TokenCallback(onToken),
        )
        if (status < 0) {
            bridge.nativeReset(handle)
            firstTurn = true
            error("MobileMoE generation failed")
        }
        if (status == 1) {
            firstTurn = true
            return false
        }
        firstTurn = false
        return true
    }

    // stop() must interrupt synchronized generate(), so it uses a separate lock.
    fun stop() {
        synchronized(handleLock) {
            val current = handle
            if (current != 0L) bridge.nativeStop(current)
        }
    }

    @Synchronized
    fun reset(newSystemInstruction: String = systemPrompt) {
        val current = handle
        check(current != 0L) { "MobileMoE model is closed" }
        bridge.nativeReset(current)
        systemPrompt = newSystemInstruction
        firstTurn = true
    }

    @Synchronized
    fun close() {
        synchronized(handleLock) {
            val current = handle
            if (current != 0L) {
                handle = 0L
                bridge.nativeClose(current)
            }
        }
    }


    companion object {
        fun validateFiles(modelPath: String): String {
            val model = File(modelPath)
            require(model.isFile && model.extension.equals("pte", ignoreCase = true)) {
                "MobileMoE requires a .pte model file"
            }
            val tokenizerDir = model.parentFile
                ?: throw IllegalArgumentException("Model directory is unavailable")
            val required = listOf("tokenizer.json", "tokenizer_config.json", "special_tokens_map.json")
            val missing = required.filterNot { File(tokenizerDir, it).isFile }
            require(missing.isEmpty()) {
                "Missing MobileMoE tokenizer files: ${missing.joinToString()}"
            }
            return tokenizerDir.absolutePath
        }
    }
}
