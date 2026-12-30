package com.google.ai.edge.gallery.runtime

/**
 * JNI bridge to the ExecuTorch 1.6.0 Llama runner built with MobileMoE's required
 * TorchAO INT4 and quantized-MoE kernels.
 */
internal class MobileMoEBridge {
    companion object {
        init {
            System.loadLibrary("mobilemoe")
        }
    }

    external fun nativeCreate(
        modelPath: String,
        tokenizerDirectory: String,
        cpuThreads: Int,
    ): Long

    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        maxNewTokens: Int,
        temperature: Float,
        callback: TokenCallback,
    ): Boolean

    external fun nativeStop(handle: Long)
    external fun nativeReset(handle: Long)
    external fun nativeClose(handle: Long)

    fun interface TokenCallback {
        fun onToken(piece: String)
    }
}
