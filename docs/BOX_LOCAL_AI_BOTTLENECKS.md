# Box Local AI: Bottlenecks and Persistent KV Cache

## Findings from the source audit

### GGUF / llama.cpp

- Before this change, every chat turn formatted and tokenized the entire conversation, then cleared llama.cpp memory. That discarded the previous turn's KV tensors and forced old context to be evaluated again.
- The GGUF path now has a conversation-scoped persistent state path using the pinned llama.cpp session-state API.
- The cache restores only when its saved token sequence is an exact prefix of the current prompt. A mismatch, unreadable file, changed model fingerprint, changed context/batch/thread configuration, or changed chat template discards the snapshot and falls back to full prefill.
- llama.cpp session files serialize memory state but do not preserve the final-token logits. The snapshot therefore removes the final processed token from KV memory and its token list; that token is decoded again after restoration to recreate logits.
- While the process remains alive, a matching resident KV prefix is reused directly rather than reading a large snapshot from storage on every turn.
- Snapshots are written to a temporary file and renamed into place. Stale temporary files are cleaned up, and an LRU-style pruning pass caps state files at 512 MiB total.
- Snapshots are scoped by the encrypted chat's conversation ID and stored in the app-private `noBackupFilesDir/kv-cache` directory. The snapshot files are not SQLCipher-encrypted; they are private app files and excluded from Android backup.
- Only completed turns are saved. A cancelled or failed generation leaves the previous completed snapshot intact.

### Other source-level bottlenecks

1. **Full prompt tokenization remains:** KV reuse avoids most repeated model prefill, but the app still formats and tokenizes the complete chat history each turn.
2. **Per-token UI dispatch:** the GGUF engine switches to the main thread for every emitted token.
3. **Repeated string copying:** the Kotlin response collector concatenates the growing response and repeatedly derives the displayed delta. This can become costly for long answers.
4. **Artificial startup delay:** the chat ViewModel waits an additional 500 ms after the model instance is ready before starting inference.
5. **Misleading throughput measurement:** the native response timer starts before prompt prefill, so the displayed generation speed includes prefill time.
6. **Thread count is fixed:** the GGUF helper currently chooses `min(availableProcessors, 8)`; it does not expose a dedicated per-model thread setting here.
7. **Batch-size trade-off:** the 32–4096 batch control is independent of context size, but larger batches can increase temporary memory use. Its best value needs device measurement.

### MobileMoE / ExecuTorch

The PTE runner remains a separate cache project. It has no persistent disk KV snapshot integration in this change. Its runner's in-memory state must not be treated as a portable llama.cpp state file.

## Validation still required

- Build the updated native and Kotlin sources.
- Test save, process restart, restore, exact-prefix reuse, changed-prompt invalidation, changed-model invalidation, cancellation, and corrupted-snapshot fallback.
- Measure cold prefill time versus restored-prefix time, generation tokens/sec, state-file size, save/load time, and PSS on real Android devices.
- Add an explicit cache clear/disable control and consider encrypting state files with an Android Keystore key before treating snapshots as equivalent to the encrypted chat database.
- Investigate ExecuTorch's own state/cache APIs separately for MobileMoE.
