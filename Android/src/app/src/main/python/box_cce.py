"""Box integration for the upstream Context Compression Engine."""
import json
import shutil
import tempfile
from pathlib import Path

from cce_core.config import CCEConfig
from cce_core.engine import CCEEngine
from cce_core.ingestion import tokenizer


def compact_json(messages_json, query, cache_root, budget=4096):
    messages = json.loads(messages_json)
    system_messages = [m for m in messages if m.get("role") == "system"]
    turns = [m for m in messages if m.get("role") in ("user", "assistant", "tool")]
    original_tokens = tokenizer.count_messages(messages) + tokenizer.count(query or "") + 4
    if original_tokens <= budget or len(turns) < 2:
        return json.dumps(messages, ensure_ascii=False)

    system_text = "\n\n".join(m.get("content", "") for m in system_messages if m.get("content"))
    system_tokens = tokenizer.count(system_text) + (4 if system_text else 0)
    context_budget = max(256, budget - system_tokens)
    cache_root = Path(cache_root)
    cache_root.mkdir(parents=True, exist_ok=True)
    work_dir = Path(tempfile.mkdtemp(prefix="box-cce-", dir=str(cache_root)))
    store = None
    try:
        config = CCEConfig(
            embedder="hash",
            summarizer_mode="extractive",
            context_max_tokens=context_budget,
            hot_tier_max_turns=10,
            keep_raw_turns=True,
            base_dir=work_dir,
        )
        engine = CCEEngine(config)
        store, parsed_turns, nodes = engine.full_pipeline(turns, session_id="active")
        payload = engine.build_context(
            store, query=query or "Continue the conversation", fmt="messages"
        )
        compacted = payload.to_messages()
        cce_system = next(
            (m.get("content", "") for m in compacted if m.get("role") == "system"), ""
        )
        merged_system = "\n\n".join(x for x in (system_text, cce_system) if x)
        output = [{"role": "system", "content": merged_system}] if merged_system else []
        output.extend(m for m in compacted if m.get("role") != "system")
        if tokenizer.count_messages(output) >= original_tokens:
            return json.dumps(messages, ensure_ascii=False)
        return json.dumps(output, ensure_ascii=False)
    finally:
        if store is not None:
            try:
                store.close()
            except Exception:
                pass
        shutil.rmtree(work_dir, ignore_errors=True)
