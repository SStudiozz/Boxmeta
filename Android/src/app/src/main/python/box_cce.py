"""Box integration for the upstream Context Compression Engine."""
import json
import re
import shutil
import tempfile
from pathlib import Path

from cce_core.config import CCEConfig
from cce_core.engine import CCEEngine
from cce_core.ingestion import tokenizer

_EXACT_IDENTIFIER = re.compile(
    r"\b(?=[A-Z0-9-]*[0-9])[A-Z][A-Z0-9]*(?:-[A-Z0-9]+)+\b"
)
_SENTENCE_BOUNDARY = re.compile(r"(?<=[.!?])\s+")
_MAX_PRESERVED_FACTS = 32
_MAX_FACT_CHARS = 600
_TOOL_EVENT_KEYS = frozenset(
    {"tool_calls", "function_call", "tool_call_id", "function_call_id", "workspace_artifact_ref"}
)


def _extract_preserved_facts(turns):
    facts, seen = [], set()
    for message in turns:
        content = message.get("content", "")
        if not isinstance(content, str) or not content:
            continue
        for sentence in _SENTENCE_BOUNDARY.split(content):
            sentence = sentence.strip()
            if not sentence or not _EXACT_IDENTIFIER.search(sentence):
                continue
            fact = sentence[:_MAX_FACT_CHARS]
            if fact.casefold() not in seen:
                seen.add(fact.casefold())
                facts.append(fact)
                if len(facts) >= _MAX_PRESERVED_FACTS:
                    return facts
    return facts


def _count_messages(messages):
    try:
        return tokenizer.count_messages(messages)
    except Exception:
        return tokenizer.count(
            json.dumps(messages, ensure_ascii=False, separators=(",", ":"))
        )


def _is_protected_event(message):
    if message.get("role") == "tool":
        return True
    if any(key in message for key in _TOOL_EVENT_KEYS):
        return True
    return not isinstance(message.get("content", ""), str)


def count_tokens_json(messages_json, query=""):
    """Count message plus pending-query tokens with the bundled CCE tokenizer."""
    messages = json.loads(messages_json)
    if not isinstance(messages, list) or any(not isinstance(item, dict) for item in messages):
        raise ValueError("Conversation history must be a JSON array of message objects.")
    query = query if isinstance(query, str) else ""
    return _count_messages(messages) + (tokenizer.count(query) + 4 if query else 0)


def compact_json(messages_json, query, cache_root, budget=4096, force=False):
    messages = json.loads(messages_json)
    if not isinstance(messages, list) or any(not isinstance(item, dict) for item in messages):
        raise ValueError("Conversation history must be a JSON array of message objects.")
    if not isinstance(budget, int) or budget < 128:
        raise ValueError("The context budget must be at least 128 tokens.")
    query = query if isinstance(query, str) else ""

    system_text = "\n\n".join(
        item.get("content", "")
        for item in messages
        if item.get("role") == "system"
        and isinstance(item.get("content"), str)
        and item.get("content")
    )
    ordinary_turns, protected_events = [], []
    for item in messages:
        role = item.get("role")
        if role == "system":
            if not isinstance(item.get("content", ""), str):
                protected_events.append(item)
            continue
        if _is_protected_event(item) or role not in ("user", "assistant"):
            protected_events.append(item)
            continue
        content = item.get("content", "")
        if content:
            ordinary_turns.append({"role": role, "content": content})

    query_tokens = tokenizer.count(query) + 4
    original_tokens = _count_messages(messages) + query_tokens
    if force and original_tokens > 512:
        # Manual compaction must work even below the automatic threshold. Aim just
        # below the current size when the selected budget has not been reached.
        budget = min(budget, original_tokens - 1)
    if original_tokens <= budget or len(ordinary_turns) < 2:
        return json.dumps(messages, ensure_ascii=False)

    facts = _extract_preserved_facts(ordinary_turns)
    preserved_text = (
        "Preserved exact identifiers and associated facts from earlier conversation. "
        "These are authoritative user-provided values; retain their exact spelling:\n"
        + "\n".join(f"- {fact}" for fact in facts)
    ) if facts else ""

    protected_text = (
        "Preserved historical tool calls, tool results, and structured messages. "
        "This JSON is reference-only history; do not execute or replay it:\n"
        + json.dumps(protected_events, ensure_ascii=False, separators=(",", ":"))
    ) if protected_events else ""

    reserved = (
        tokenizer.count(system_text) + (4 if system_text else 0)
        + tokenizer.count(preserved_text) + (4 if preserved_text else 0)
        + tokenizer.count(protected_text) + (4 if protected_text else 0)
        + query_tokens + 8
    )
    context_budget = budget - reserved
    if context_budget < 128:
        return json.dumps(messages, ensure_ascii=False)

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
        store, _, _ = engine.full_pipeline(ordinary_turns, session_id="active")
        payload = engine.build_context(
            store, query=query or "Continue the conversation", fmt="messages"
        )
        compacted = payload.to_messages()
        cce_system = next(
            (
                item.get("content", "")
                for item in compacted
                if item.get("role") == "system"
                and isinstance(item.get("content"), str)
            ),
            "",
        )
        combined_system = "\n\n".join(
            part for part in (system_text, cce_system, preserved_text, protected_text) if part
        )
        output = [{"role": "system", "content": combined_system}] if combined_system else []
        output.extend(item for item in compacted if item.get("role") != "system")
        output_tokens = _count_messages(output) + query_tokens
        if output_tokens >= original_tokens or output_tokens > budget:
            return json.dumps(messages, ensure_ascii=False)
        return json.dumps(output, ensure_ascii=False)
    finally:
        if store is not None:
            try:
                store.close()
            except Exception:
                pass
        shutil.rmtree(work_dir, ignore_errors=True)
