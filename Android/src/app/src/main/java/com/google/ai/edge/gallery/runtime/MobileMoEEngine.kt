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
) {
    private val bridge = MobileMoEBridge()
    private var handle: Long = bridge.nativeCreate(modelPath, tokenizerDirectory, cpuThreads)
    private var firstTurn = true

    @Synchronized
    fun generate(
        input: String,
        maxNewTokens: Int,
        temperature: Float,
        onToken: (String) -> Unit,
    ) {
        check(handle != 0L) { "MobileMoE model is closed" }
        val prompt = buildPrompt(input)
        val completed = bridge.nativeGenerate(
            handle,
            prompt,
            maxNewTokens,
            temperature,
            MobileMoEBridge.TokenCallback(onToken),
        )
        check(completed) { "MobileMoE generation was interrupted" }
        firstTurn = false
    }

    fun stop() {
        val current = handle
        if (current != 0L) bridge.nativeStop(current)
    }

    @Synchronized
    fun reset() {
        check(handle != 0L) { "MobileMoE model is closed" }
        bridge.nativeReset(handle)
        firstTurn = true
    }

    @Synchronized
    fun close() {
        val current = handle
        if (current != 0L) {
            handle = 0L
            bridge.nativeClose(current)
        }
    }

    private fun buildPrompt(input: String): String {
        require(input.isNotBlank()) { "Message cannot be empty" }
        val prefix = if (firstTurn) "<|begin_of_text|>" else ""
        return prefix +
            "<|header_start|>user<|header_end|>\n\n" +
            input +
            "<|eot|><|header_start|>assistant<|header_end|>\n\n"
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
