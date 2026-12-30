# MobileMoE Android runtime

Box routes imported `.pte` models to a dedicated ExecuTorch runtime. GGUF continues to use llama.cpp; PTE files are never sent to the GGUF loader.

## Runtime compatibility

- ExecuTorch **1.6.0**, matching the published MobileMoE PTE export.
- Android **ARM64 CPU** only.
- The native runner is built from the matching ExecuTorch source and includes:
  - XNNPACK and optimized CPU kernels.
  - TorchAO low-bit INT4 kernels.
  - The optimized quantized-MoE kernels used by MobileMoE's routed experts.
  - The official ExecuTorch Llama text runner and Hugging Face tokenizer adapter.
- The generic Maven Central `executorch-android` AAR is intentionally not used: it omits the TorchAO kernels required by this model.
- Text input only. Image/audio input and tool calling are not advertised for this runtime.
- The runtime keeps the model and KV cache loaded across chat turns. The chat prompt uses the MobileMoE header/EOT template and only sends each new user turn after the initial BOS prompt.

## Importing a model

1. Choose **Import model** and select `model.pte`.
2. When prompted, select the folder containing all three tokenizer files:
   - `tokenizer.json`
   - `tokenizer_config.json`
   - `special_tokens_map.json`
3. The app copies the PTE and tokenizer files into one private model bundle and validates all required files before adding the model.
4. The imported model appears in AI Chat and Prompt Lab. It is not offered in image/audio or tool-enabled agent tasks.

No model weights are bundled in the APK. The model is supplied by the user.

## Reproducible ARM64 runtime build

Run `bash scripts/build-mobilemoe-android.sh` on a Linux build host with:
- Python 3.12
- Android SDK and NDK **28.2.13676358** (r28c)
- Network access for the pinned source/dependency downloads

The script pins ExecuTorch tag `v1.6.0` to commit `4776f71b6f0daa5dfc7d758d5836fc1cc0d40154`, installs CPU-only PyTorch 2.15.0, builds the ExecuTorch Android runtime with the required TorchAO/MoE kernels, compiles the JNI bridge, and stages `libmobilemoe.so` under the app's ARM64 `jniLibs`.

The Android build workflow runs this script before compiling and packaging the APK. It also runs the app's unit tests. The resulting APK is ARM64-capable for MobileMoE; the rest of the app retains its existing ABI configuration.

## Model license and device memory

The official MobileMoE PTE model card identifies the weights as being under Meta's **FAIR Noncommercial Research License**. Check and follow that license before redistributing or using the model in a commercial product.

The S/M/L PTE weights are approximately 0.95 GB / 2.12 GB / 4.01 GB. The PTE file size is not the full runtime memory requirement: tokenizer state, activations, KV cache, and the Android process all need additional memory. Start with the S model on memory-constrained devices and keep generation/context limits conservative.

## Boundaries

- This runtime does not claim that a PTE model can run with the stock ExecuTorch AAR.
- The custom JNI library is built for `arm64-v8a`; PTE initialization reports an explicit error on other ABIs.
- A successful build verifies compilation and packaging, not performance or memory safety on every phone. Device inference and PSS/token-throughput measurements remain separate acceptance tests.
 

## PTE KV persistence boundary

The current MobileMoE integration keeps the ExecuTorch KV cache resident in the loaded
runner between chat turns, but it does **not** persist that cache across app-process
restarts. The pinned ExecuTorch 1.6.0 `TextLLMRunner` exposes `generate`, `prefill`,
`reset`, and `stop`; its module, decoder, IO manager, and token position are private,
and it has no generic KV snapshot/restore API. The generic Llama runner also uses an
IO manager that expects the standard two-input model contract. Dumping arbitrary PTE
module memory would not produce a stable or safe snapshot format.

Real PTE KV persistence requires a matching model-export contract: the PTE must expose
its KV tensors (or dedicated save/restore methods), the current token position, and any
sliding-window/cache metadata, together with a versioned layout identity. The Android
runtime can then serialize the exported state atomically and validate it before restore.
Until such an export is supplied, the app deliberately avoids fake persistence by
replaying the transcript and calling it a KV restore.

## GGUF memory controls

Imported GGUF models expose a configurable context size (256–8192 tokens, default
2048). Requested context is capped to the context length declared by the GGUF. The
prompt batch default is 256 (still user-adjustable up to 4096); this lowers default
temporary prefill memory while retaining a larger user-selectable ceiling.
