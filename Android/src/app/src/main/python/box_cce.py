"""Box integration for the upstream Context Compression Engine."""
import json
import re
import shutil
import tempfile
from pathlib import Path

from cce_core.config import CCEConfig
from cce_core.engine import CCEEngine
from cce_core.ingestion import tokenizer


# Exact identifiers often carry decisions that abstractive/extractive summaries
# should not be allowed to silently rewrite or omit (model names, export profiles,
# issue IDs, deployment labels, and similar user-provided values).
_EXACT_IDENTIFIER = re.compile(
    r"\\b(?=[A-Z0-9-]*[0-9])[A-Z][A-Z0-9]*(?:-[A-Z0-9]+)+\\b"
)
_SENTENCE_BOUNDARY = re.compile(r"(?<=[.!?])\\s+")
_MAX_PRESERVED_FACTS = 32
_MAX_FACT_CHARS = 600


def _extract_preserved_facts(turns):
    facts = []
    seen = set()
    for message in turns:
        content = message.get("content", "")
        if not isinstance(content, str) or not content:
            continue
        for sentence in _SENTENCE_BOUNDARY.split(content):
            sentence = sentence.strip()
            if not sentence or not _EXACT_IDENTIFIER.search(sentence):
                continue
            fact = sentence[:_MAX_FACT_CHARS]
            normalized = fact.casefold()
            if normalized in seen:
                continue
            seen.add(normalized)
            facts.append(fact)
            if len(facts) >= _MAX_PRESERVED_FACTS:
                return facts
    return facts


def compact_json(messages_json, query, cache_root, budget=4096):
    messages = json.loads(messages_json)
    system_messages = [m for m in messages if m.get("role") == "system"]
    turns = [m for m in messages if m.get("role") in ("user", "assistant", "tool")]
    original_tokens = tokenizer.count_messages(messages) + tokenizer.count(query or "") + 4
    if original_tokens <= budget or len(turns) < 2:
        return json.dumps(messages, ensure_ascii=False)

    system_text = "\\n\\n".join(
        m.get("content", "") for m in system_messages if m.get("content")
    )
    preserved_facts = _extract_preserved_facts(turns)
    preserved_text = ""
    if preserved_facts:
        preserved_text = (
            "Preserved exact identifiers and associated facts from earlier conversation. "
            "These are authoritative user-provided values; retain their exact spelling:\\n"
            + "\\n".join(f"- {fact}" for fact in preserved_facts)
        )

    preserved_tokens = tokenizer.count(preserved_text) + (4 if preserved_text else 0)
    system_tokens = tokenizer.count(system_text) + (4 if system_text else 0)
    context_budget = max(256, budget - system_tokens - preserved_tokens)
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
        merged_system = "\\n\\n".join(
            x for x in (system_text, cce_system, preserved_text) if x
        )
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
