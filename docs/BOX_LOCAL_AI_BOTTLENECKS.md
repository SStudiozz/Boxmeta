# Box Local AI: performance status

This document records the current implementation state. It is not a roadmap of already-completed work.

## Implemented

- GGUF uses a conversation-scoped persistent KV state and restores only an exact token prefix. Cache invalidation and snapshot handling remain in the existing cache implementation.
- GGUF native completion batches up to four tokens and yields after roughly 33 ms. The Kotlin engine also coalesces UI callbacks to roughly 33 ms or 64 accumulated characters.
- MobileMoE coalesces token pieces before crossing JNI, with a four-piece / 33 ms flush target.
- Native GGUF prompt-prefill time and generation time are measured separately. Decode tokens/sec is calculated from generation time after prompt prefill; prefill tokens/sec is reported separately.
- Decode thread defaults prefer high-frequency CPU cores; batch-prefill threads default to the available logical CPUs. Per-model thread settings remain configurable.
- The batch-size control is independent of context size and bounded to 32–4096.
- Chat streaming now normalizes only each newly received delta rather than rescanning the entire accumulated answer. A trailing backslash is held across chunks so split escaped-newline sequences remain correct.
- Markdown rendering is deferred until generation completes; plain text is used during streaming to avoid repeatedly reparsing the growing document.
- The artificial 500 ms pause after the model becomes ready has been removed.

## Remaining performance investigation

- **Full prompt formatting and tokenization:** the complete formatted conversation is still tokenized on each turn before the native cache checks/reuses its matching KV prefix. This is the remaining source-level repeated work. An incremental tokenizer must preserve exact chat-template and token-boundary behavior; it should not be changed without a correctness test against full tokenization.
- **Device profiling:** real decode tokens/sec, prefill speed, memory pressure, and sustained thermal behavior still need measurements on target Android hardware. CI can validate compilation and unit tests, but cannot establish a device-specific tokens/sec gain.

Do not report UI-streaming improvements as a raw model decode-speed increase. The removed delay improves readiness-to-inference latency, while delta-only processing and deferred Markdown rendering reduce response-display overhead.
