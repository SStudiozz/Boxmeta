# Box LiteMoE: architecture and performance audit

Audit target: SStudiozz/Boxmeta, fork of jegly/Box.
Audit date: 2026-12-30.
This records source-inspection findings, not measured device benchmarks.

## Confirmed structure
- Kotlin + Jetpack Compose Android app.
- Existing inference engines: LiteRT-LM and custom JNI llama.cpp module (:smollm).
- Stable Diffusion is a separate native module (:stablediffusion).
- Whisper is a separate native module (:whisper), included by the app.
- Chat persistence already uses Room + SQLCipher and a Keystore-derived database passphrase.
- No ExecuTorch/MobileMoE engine integration exists yet.
- App and native modules declare minSdk 35. Android 15 is supported; older Android versions are not.

## APK/build size findings
Tracked ARM64 native payload includes:
- libQnnHtpPrepare.so: about 74.51 MiB.
- Five QNN HTP skeleton libraries: about 49.8 MiB combined.
- QNN runtime/support libraries: several additional MiB.
- LiteRT dispatch libraries for Google Tensor, MediaTek, and Qualcomm.

QNN is Qualcomm-specific, not Google Tensor. Removing Google Tensor dispatch does not remove QNN. Verify backend references before deleting either family.

The llama.cpp CMake project builds a universal library plus multiple ARM64 variants (v8, v8.2 FP16, dotprod, v8.4, SVE, I8MM combinations). Verify which shared objects Gradle packages. Prefer fewer safe variants or runtime dispatch, but don't remove variants until CPU feature selection and packaging are tested.

## Inference and memory findings
- LlamaCppModelHelper selects up to eight threads from availableProcessors(). This is not a measured optimum for a mixed-core phone. Add Auto / Battery / Fast profiles and benchmark thread counts rather than forcing all cores.
- Native llama.cpp context setup sets both n_ctx and n_batch to the full context size. This can inflate prompt-processing memory. Separate them: preserve configured context, cap batch to a smaller tunable value with a low-memory default.
- GGUF loading uses mmap by default. Preserve it; don't enable mlock by default on memory-constrained Android.
- The JNI engine keeps llama context/KV state in process memory. The inspected bridge exposes no KV save/restore operation.
- Chat text persistence and KV-cache persistence are different. Room messages can rebuild a prompt, but do not restore computed attention KV tensors.
- LlamaCppEngine reset closes and recreates the context, deliberately discarding its KV cache.
- No MobileMoE/ExecuTorch engine path exists yet.

## Persistent cache proposal
Implement a per-model, per-conversation cache under app-private files:
- Cache key includes model content hash or immutable revision, engine/backend version, tokenizer and chat-template identity, context/RoPE settings, cache format version, and conversation/prompt-prefix identity.
- Separate namespaces per model and conversation; never reuse KV state across incompatible models or settings.
- Atomic writes (temporary file then rename), integrity checks, and discard corrupt/stale snapshots.
- LRU/size quota, per-model enable/disable, clear-cache controls, conservative default quota.
- Keep large KV files out of SQLCipher row storage by default. App-private storage is the baseline; add streaming encryption only if required by the threat model.
- Save only at safe generation boundaries, never while native inference mutates the context.
- Keep conversation text in Room as the durable source of truth. If a KV snapshot is invalid, rebuild from messages.
- Expose cache size and hit/miss status in diagnostics.

### Backend compatibility
1. llama.cpp / GGUF: feasible if the exact pinned llama.cpp revision exposes stable state/context serialization APIs. Add JNI save/restore and test exact-token continuation after process death. Verify API availability against the pinned submodule commit first.
2. LiteRT-LM: not yet confirmed. Inspect the exact 0.10.0 Android runtime public cache/state APIs. If KV export/import is unavailable, persist tokenized prompt/history and rebuild runtime cache; don't call that a KV-cache hit.
3. MobileMoE / ExecuTorch PTE: separate adapter. Persistent KV state is possible only if the model program and runtime expose a compatible cache serialization contract. A PTE file alone does not guarantee this.

## Planned lean build
- Remove Whisper module, dependency, manifest microphone permission only if no remaining audio feature needs it, UI routes, bindings, and submodule reference as one complete change.
- Remove Google Tensor dispatch and related code only after tracing LiteRT backend registration. Keep MediaTek and Qualcomm initially; MediaTek dispatch presence does not guarantee the Helio G85 has a usable compatible NPU delegate.
- Keep model weights out of the APK. Retain model metadata/catalog and user import/download flows. Audit all assets and transitive dependencies before deleting anything.
- Keep Stable Diffusion optional initially; it is a separate native capability and can be removed in a later measured size pass.
- Add ExecuTorch/MobileMoE as an independent engine adapter; do not route PTE through llama.cpp.
- Add low-memory inference profiles and optional UI render scale only after profiling. UI render resolution will not directly speed up CPU token generation.
- Downsample only raster UI assets whose dimensions exceed display needs. Do not blindly compress model weights or arbitrary binaries.

## Verification gates
- Build release ARM64 APK and inspect APK contents to prove removed libraries are absent.
- Confirm no Whisper references, screens, permissions, or submodule remain dangling.
- Confirm MediaTek dispatch loads safely and falls back when unavailable.
- Test model load, generation, cancellation, reset, process restart, and corrupt-cache recovery.
- Benchmark prompt-processing tokens/sec, generation tokens/sec, peak PSS/RSS, cold/warm load time, battery/thermal behavior, APK size, and cache hit/miss latency.
- Do not claim speedups without target-device measurements.


## User-confirmed target priorities (2026-12-30)
- Remove Qualcomm-specific QNN libraries and Qualcomm LiteRT dispatch as well as Google Tensor dispatch. The target is a lean MediaTek-first build; keep MediaTek code only where it is genuinely compatible and retain a CPU fallback. Trace all references before deleting native binaries so the app does not fail at load time.
- Add an app-level render scale / low-resolution mode. Lower-resolution render targets and appropriately scaled raster assets can reduce GPU work and graphics-buffer memory, potentially leaving more system RAM available to inference. Measure actual PSS and GPU memory where available; this is not a guaranteed increase in model token throughput.
- Make the render scale configurable (e.g. Native / 75% / 50%) and keep text/UI layout legible. Prefer scaling expensive image/canvas/surface rendering rather than shrinking Compose text and touch targets.
- Optimize total memory headroom for concurrent inference: measure app baseline PSS before and after disabling optional media features, then measure model load and peak inference memory.
- Qualcomm and Google Tensor are both out of the target hardware scope. Do not retain either backend merely for theoretical device coverage.
