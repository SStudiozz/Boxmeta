# MobileMoE multi-token decoding and persistent KV design

This document records the implementation boundary for the pinned ExecuTorch 1.6.0
MobileMoE PTE runtime. It deliberately distinguishes real model-side batching from
UI callback batching.

## Current behavior

- Box uses the official ExecuTorch 1.6.0 \`TextLLMRunner\` and its
  \`TextTokenGenerator\`.
- The pinned generator's KV-cache path constructs a token tensor with shape
  \`[1, 1]\` and advances the decode position once per model call. The source
  explicitly documents this as a single-token KV decode path.
- The existing JNI callback coalescing (up to four decoded text pieces or 33 ms)
  reduces JNI/UI callback overhead. It does **not** batch model forward passes
  and does not increase model tokens generated per pass.
- MobileMoE PTE's \`max_seq_length=640\` is the longest prompt-prefill chunk,
  not a four-token autoregressive decode setting. The exported model has an
  8,192-token KV context.
- The current runner keeps KV state resident between turns in one process.
  It does not expose a stable generic KV snapshot/restore API.

## Real ways to generate 2–4 tokens per target pass

Ordinary autoregressive generation cannot independently predict the next four
tokens from one ordinary next-token logits vector: token 2 depends on token 1,
and so on. Changing \`max_new_tokens\`, callback flush count, or input batch size
does not solve that dependency.

### Preferred: speculative decoding with a draft model

1. Keep MobileMoE as the target model.
2. Add a smaller draft model that uses the exact same tokenizer/vocabulary and
   compatible token IDs. It proposes 2–4 candidate tokens.
3. Add a target verification method to the exported PTE. It must accept a
   short token block and corresponding positions, and return logits for every
   candidate position in one target invocation.
4. Verify the proposed prefix against target logits using a correct
   speculative-sampling algorithm. For greedy decoding, accept matching
   candidates and emit the target's first mismatch. For sampling, implement
   the probability correction/rejection rule; do not simply compare argmax.
5. Commit only accepted tokens to the target KV cache. On rejection, roll back
   the unaccepted suffix before continuing. A verifier that leaves rejected
   tokens in the KV cache is incorrect.
6. Keep proposal width configurable at 2, 3, or 4, and adapt it using measured
   acceptance rate and end-to-end tokens/second.

A smaller MobileMoE-S PTE is a possible research draft for MobileMoE-M/L because
the model family publishes matching vocabulary sizes. It is not automatically a
drop-in draft: tokenizer hashes, special-token IDs, chat template, logits
semantics, and quality must be checked. Its extra resident weights and KV cache
may make it a poor fit on low-RAM phones. A compact dedicated draft model or a
trained EAGLE-style draft head may be more practical, but requires compatible
training/export work.

### Alternative: model-native multi-token prediction

Train or fine-tune an auxiliary prediction head that predicts a short future
block from target hidden states, then export a verification path. This avoids
running a separate full draft LLM, but requires model training and a new PTE
export; it cannot be enabled by changing Android runtime flags.

### Not recommended: blindly passing 2–4 tokens to the existing decode method

The current PTE runner path is explicitly single-token for KV decode. Passing a
larger tensor without a matching exported method, cache-position semantics,
per-position logits, and rollback/commit behavior can produce invalid cache
state or incorrect output. Keep the existing one-token decode as the safe
fallback until the exported model contract is changed.

## Persistent PTE KV: feasible model/export contract

The supported route is to expose the cache state deliberately in the PTE export,
not to dump arbitrary process memory.

The PTE should provide model-specific methods with a documented stable contract,
for example:

- \`get_kv_state()\`: return every layer's key/value buffers, current cache
  position, and any sliding-window/rope/cache metadata.
- \`set_kv_state(...)\`: validate and copy a previously saved state into the
  model-owned cache buffers.
- \`reset_kv_state()\`: clear the cache and reset its position.
- Optional \`verify_block(tokens, positions)\`: the multi-token verifier described
  above.

The Android runtime would need a custom runner or a small fork of
\`TextLLMRunner\`: in the pinned version the stock runner owns its Module,
decoder, IO manager, and position privately, and exposes no general state
snapshot API. The custom runner must keep the same tokenizer, prompt template,
sampling rules, and cache position in sync with the exported PTE methods.

### Snapshot file format

Use a versioned binary snapshot, not raw object/process memory. Header fields:

- format version and model/PTE SHA-256;
- tokenizer and chat-template SHA-256;
- model scale, layer count, KV-head count, head dimension, cache dtype/layout;
- cache position, context limit, sliding-window state and rope metadata;
- tensor count, tensor shapes/byte lengths, and a checksum for each payload.

Write to a temporary file, fsync, then atomically rename. Validate all header
fields and payload sizes before allocating/restoring. Reject snapshots for a
different model build or tokenizer. Encrypt per-conversation snapshots using
Android Keystore-backed keys and delete them when the conversation/model is
deleted. Checkpoint at turn boundaries first; per-token writes would add
unnecessary storage I/O.

### If the PTE cannot be re-exported

The safe fallback is to persist token IDs/transcript and replay them into a fresh
runner after process death. This is transcript restoration, not KV restoration.
Box already follows this general recovery path. Do not label it persistent KV.

## Memory estimate

For a conventional FP16 KV cache, the approximate raw cache size is:

\`2 × layers × KV_heads × head_dim × context_tokens × 2 bytes\`

Using the published MobileMoE architecture at 8,192 context tokens gives
approximately 320 MiB for S (20 layers), 416 MiB for M (26 layers), and
512 MiB for L (32 layers). These are estimates assuming FP16 cache tensors;
the actual exported PTE cache dtype/layout must be inspected before using them
as device budgets. Snapshot files are roughly the same size as the live cache
unless compressed; compression costs CPU and may not help much on numeric data.

## Required acceptance tests

### Decode/speculation
- Compare output tokens and stopping behavior against the existing greedy
  baseline for proposal widths 2, 3, and 4.
- Test first-token mismatch, partial acceptance, full acceptance, EOS inside a
  proposed block, max-token boundary, cancellation, and context boundary.
- Verify cache position and cache contents after every acceptance/rejection.
- For sampling, statistically validate the output distribution against the
  baseline; greedy-only correctness is not sufficient.
- Benchmark target-only and draft+target on device: prompt prefill time,
  decode time, accepted tokens per target pass, acceptance rate, tokens/second,
  peak PSS, and thermal throttling.

### KV snapshot/restore
- Round-trip an empty cache and caches after short/long prompts.
- Compare next-token logits/output before and after restore.
- Reject truncated, corrupted, wrong-model, wrong-tokenizer, wrong-dtype,
  wrong-shape, and wrong-version snapshots.
- Test interrupted writes, low storage, process death, and concurrent chat
  sessions. A failed restore must fall back to transcript replay, never use
  partially restored state.

## Current decision

Do not expose a fake "decode batch size" slider against the current PTE. First
obtain or produce a PTE with a block-verification and cache-state export
contract. Then implement speculative decoding and KV snapshots together, since
both need explicit cache commit/rollback and position handling.
