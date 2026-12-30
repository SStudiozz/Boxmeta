package com.google.ai.edge.gallery.runtime

import java.io.File

internal enum class MobileMoEGenerationOutcome { COMPLETED, STOPPED, TOKEN_LIMIT_REACHED }

internal fun mobileMoEOutcomeForStatus(status: Int): MobileMoEGenerationOutcome = when (status) {
    0 -> MobileMoEGenerationOutcome.COMPLETED
    1 -> MobileMoEGenerationOutcome.STOPPED
    2 -> MobileMoEGenerationOutcome.TOKEN_LIMIT_REACHED
    else -> throw IllegalStateException("Unknown MobileMoE generation status: $status")
}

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
    private var activeSessionId: String? = null
    private var sessionInitialized = false
    @Volatile private var stopRequested = false
    private var systemPrompt: String = systemInstruction

    @Synchronized
    fun generate(
        input: String,
        maxNewTokens: Int,
        temperature: Float,
        onToken: (String) -> Unit,
        sessionId: String? = null,
        historyJson: String? = null,
        sessionSystemInstruction: String? = null,
    ): MobileMoEGenerationOutcome {
        val currentHandle = handle
        check(currentHandle != 0L) { "MobileMoE model is closed" }
        // A chat must never inherit another chat's live KV. Rebuild after process death
        // from the encrypted Room transcript, then keep the restored KV resident.
        val requestedSessionId = sessionId?.takeIf { it.isNotBlank() } ?: activeSessionId
        val restoreSession = !sessionInitialized || requestedSessionId != activeSessionId
        if (restoreSession) {
            if (sessionInitialized) bridge.nativeReset(currentHandle)
            firstTurn = true
            // Empty is meaningful: it clears a previous chat's system prompt.
            if (sessionSystemInstruction != null) systemPrompt = sessionSystemInstruction
        }
        val prompt = if (restoreSession && !historyJson.isNullOrBlank()) {
            MobileMoEChatPrompt.forSavedConversation(historyJson, input, systemPrompt)
        } else {
            MobileMoEChatPrompt.forUserMessage(input, firstTurn, systemPrompt)
        }
        val status = bridge.nativeGenerate(
            currentHandle,
            prompt,
            maxNewTokens,
            temperature,
            MobileMoEBridge.TokenCallback(onToken),
        )
        if (status < 0) {
            bridge.nativeReset(currentHandle)
            firstTurn = true
            sessionInitialized = false
            activeSessionId = null
            error("MobileMoE generation failed")
        }
        val outcome = mobileMoEOutcomeForStatus(status)
        if (outcome == MobileMoEGenerationOutcome.STOPPED || stopRequested) {
            if (stopRequested) runCatching { bridge.nativeReset(currentHandle) }
            firstTurn = true
            sessionInitialized = false
            activeSessionId = null
            return MobileMoEGenerationOutcome.STOPPED
        }
        firstTurn = false
        sessionInitialized = true
        activeSessionId = requestedSessionId
        return outcome
    }

    // Clear this before launching a new request, never inside generate(), so a stop
    // tapped before its coroutine starts cannot be erased.
    @Synchronized
    fun beginGeneration() {
        synchronized(handleLock) {
            val current = handle
            // A stop can arrive just after native generation returned but before the
            // UI's final callback. Consume that pending stop here, resetting the
            // interrupted KV state before accepting a fresh user turn.
            if (stopRequested && current != 0L) {
                bridge.nativeReset(current)
                firstTurn = true
                sessionInitialized = false
                activeSessionId = null
            }
            stopRequested = false
        }
    }

    // stop() must interrupt synchronized generate(), so it uses a separate lock.
    fun stop() {
        synchronized(handleLock) {
            stopRequested = true
            val current = handle
            if (current != 0L) bridge.nativeStop(current)
        }
    }

    @Synchronized
    fun reset(newSystemInstruction: String = systemPrompt) {
        val current = handle
        check(current != 0L) { "MobileMoE model is closed" }
        bridge.nativeReset(current)
        stopRequested = false
        systemPrompt = newSystemInstruction
        firstTurn = true
        sessionInitialized = false
        activeSessionId = null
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
