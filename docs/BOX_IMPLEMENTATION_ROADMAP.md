# Box LiteMoE + Box Sandbox — implementation roadmap

Ordered from low-risk cleanup to the hardest Android-native work. Based on the current `box-lite-moe` source tree and the separate Linux Box Code reference.

## Guardrails

- Keep the existing maximum-core/thread selection. It is not a work item.
- Preserve LiteRT-LM, llama.cpp, Stable Diffusion, model import/download, encrypted chat history and existing agent skills.
- Keep MediaTek dispatch and CPU fallback. Do not claim Helio G85 NPU acceleration without a real device test.
- Do not bundle model weights.
- Do not call the sandbox secure or resource-limited until enforcement is implemented and measured.
- Keep Compose text and touch targets at native resolution; scale expensive rendering surfaces only.
- Treat B0x GPL-3.0 code as an architectural reference; do not copy it into the Apache-2.0 Android app without a deliberate licensing decision.

## Phase 1 — source and payload cleanup (easy)

1. Remove the Whisper Android feature, module, JNI implementation and submodule reference.
2. Remove Qualcomm QNN runtime, Qualcomm LiteRT dispatch/compiler plugin and Google Tensor dispatch payloads.
3. Keep MediaTek dispatch/compiler plugin and generic CPU paths.
4. Keep `RECORD_AUDIO`: Android speech recognition and audio-clip capture still use microphone functionality.
5. Verify dependency graph, manifest merge, native library inventory and absence of stale code references.

Status: source cleanup committed; build/device verification still required. The existing llama.cpp maximum-core selection was preserved.

## Phase 2 — build integrity and measurement (easy–medium)

1. Add reproducible Gradle build checks and source-level regression checks.
2. Verify packaged APK native libraries and compare APK/AAB sizes before and after cleanup.
3. Record baseline app PSS, model-load peak memory, idle memory, token throughput and image-generation memory.
4. Keep existing maximum-core selection unchanged; test it rather than replacing it.

## Phase 3 — inference memory optimization (medium)

1. Separate llama.cpp context length from batch size (implemented: context remains unchanged).
2. Expose a per-imported-GGUF maximum prompt batch setting (32–2048, default 512); benchmark the trade-off before tuning further.
3. Add an optional Rust batch-policy static library behind `BOX_ENABLE_RUST_BATCH_POLICY`; the C++ fallback remains the default until Rust Android targets are installed and verified.

The Rust slice is deliberately narrow: it validates and bounds the configured batch size, while llama.cpp remains the inference engine. To opt in, install Rust/Cargo and the matching Android target with `rustup target add aarch64-linux-android` (or the target matching the selected ABI), then configure CMake with `-DBOX_ENABLE_RUST_BATCH_POLICY=ON`. The default build does not require Rust and uses the equivalent C++ fallback. Rust cross-compilation has not yet been run in CI or on-device.
4. Preserve GGUF mmap; do not enable mlock by default.
5. Instrument actual PSS and generation throughput across context sizes.
6. Add cache interfaces only after confirming the pinned engine exposes stable state serialization APIs.

## Phase 4 — MobileMoE / ExecuTorch (medium–hard)

1. Select and pin a compatible ExecuTorch Android runtime version.
2. Add a dedicated PTE engine adapter; never route PTE through llama.cpp.
3. Validate model.pte plus tokenizer/config files and chat-template behavior.
4. Add model import/metadata, cancellation, lifecycle cleanup and error reporting.
5. Integrate agent tool calls only after normal generation works reliably.

## Phase 5 — rendering profiles (medium–hard)

1. Add Native 100%, Balanced 75% and Potato 50% preferences.
2. Apply scale only to expensive image/canvas/preview/render targets.
3. Keep Compose text, controls and touch targets crisp.
4. Measure PSS/GPU memory; do not promise higher token throughput from render scaling.

## Phase 6 — ARM64 userspace (hard)

1. Audit and pin myrootfs builder and ARM64 output.
2. Build a minimal read-only runtime root with BusyBox and only required shared libraries.
3. Add a small Python runtime; exclude compilers, Android SDK/NDK, Gradle, systemd and desktop packages.
4. Keep persistent workspace separate from read-only runtime and ephemeral /tmp.
5. Test startup, script execution, file operations and cleanup on Android.

## Phase 7 — Android supervisor and enforcement (hardest)

1. Prototype an isolated Android service/process and inspect actual device kernel capabilities.
2. Broker workspace file access and downloads; never expose app-private paths wholesale.
3. Apply enforceable CPU, memory, process-count, storage and time limits where supported.
4. Detect unsupported controls and fail closed or clearly downgrade; watchdogs are not a substitute for hard limits.
5. Verify the whole worker process tree's PSS/RSS, not just Python heap usage.
6. Treat the 100 MB target / 150 MB ceiling as acceptance criteria, not assumed capabilities.

## Phase 8 — agent terminal and controlled network (hard)

1. Add persistent shell sessions, cwd, environment, stdin/stdout/stderr, exit codes and cancellation.
2. Add file read/write/list/move/delete tools restricted to the workspace.
3. Add approval prompts for downloads and package installation, with URL, size, destination and timeout checks.
4. Explicitly exclude APK compilation and heavyweight build toolchains.

## Phase 9 — optional browser worker (hard)

1. Launch only on explicit request, in a separate restricted worker.
2. Load local HTML with no access to app-private data.
3. Capture screenshots, console logs, JavaScript exceptions and failed requests.
4. Add basic interaction testing and shutdown/release checks.
5. Add image-understanding only if a vision-capable model/runtime is available.

## Phase 10 — artifact preview/export and Context Manager (hard)

1. Add safe previews for HTML, images, video, PDF, Markdown and code.
2. Add ZIP/export flows with explicit user-selected destinations.
3. Add manual and automatic context compaction with configurable threshold and light/balanced/heavy modes.
4. Preserve latest user request, active task state, decisions, file paths and useful tool results.
5. Never invent missing context; make original chat history recoverable.

## Acceptance gates

- Removed payloads are absent from packaged outputs.
- Existing LiteRT-LM, llama.cpp, Stable Diffusion, downloads and chat persistence still build and function.
- MobileMoE PTE inference works independently of GGUF.
- Render profiles scale render targets without shrinking text or touch controls.
- Sandbox limits are enforced by verified OS controls or reported as unsupported.
- Sandbox cannot access files outside its brokered workspace or crash the inference process.
- Terminal approvals, browser isolation, screenshots/logs and artifact exports pass tests.
- Context compaction preserves active task continuity.

## Current implementation boundary

This phase removes Whisper and the unused Qualcomm/Google Tensor payloads, adds a configurable batch-size control for imported GGUF models, and adds an optional Rust batch-policy library with a C++ fallback. The Rust build path is not yet compiled or enabled by default. No MobileMoE engine, sandbox runtime, supervisor, terminal, browser worker, artifact manager or Context Manager is claimed as implemented.
