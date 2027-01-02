#!/usr/bin/env python3
"""Smoke test for Boxmeta's pinned CCE Python adapter."""
from __future__ import annotations

import json
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "Android/src/app/src/main/python"))

from cce_core.ingestion import tokenizer  # noqa: E402
import box_cce  # noqa: E402


def main() -> None:
    system_prompt = "You are Boxmeta's offline assistant. Preserve project constraints."
    pending_call = {
        "role": "assistant",
        "content": "",
        "tool_calls": [{
            "id": "call_BUILD-77",
            "type": "function",
            "function": {
                "name": "inspect_build",
                "arguments": "{\"build_id\":\"BUILD-77\",\"mode\":\"static\"}",
            },
        }],
    }
    tool_result = {
        "role": "tool",
        "tool_call_id": "call_BUILD-77",
        "name": "inspect_build",
        "content": "{\"build_id\":\"BUILD-77\",\"state\":\"blocked\",\"detail\":\"No compiler available\"}",
    }
    artifact_card = {
        "role": "assistant",
        "workspace_artifact_ref": True,
        "content": (
            "Attached workspace artifact card: name=main.js; "
            "path=/workspace/projects/indie/build/main.js; "
            "mime=application/javascript; size_bytes=18422; "
            "description=Current game source file."
        ),
    }
    messages: list[dict[str, object]] = [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": "Record the deployment export profile decision."},
        {"role": "assistant", "content": "The locked deployment export profile is ORCHID-47. Preserve that exact identifier."},
        pending_call,
        tool_result,
        artifact_card,
    ]
    filler = (
        "Routine offline build validation, UI state review, and model loading notes. "
        "No change to the selected runtime, package layout, or application behavior. "
    )
    for index in range(54):
        messages.append({"role": "user", "content": f"Status update {index}: " + filler * 5})
        messages.append({"role": "assistant", "content": f"Status {index} saved. " + filler * 5})
    messages.extend([
        {"role": "user", "content": "This newest turn must remain available: LATEST-KEEP-19."},
        {"role": "assistant", "content": "Confirmed. LATEST-KEEP-19 is the current checkpoint."},
    ])

    before_tokens = box_cce._count_messages(messages)
    query = "What deployment export profile was selected?"
    counted_tokens = box_cce.count_tokens_json(json.dumps(messages, ensure_ascii=False), query)
    assert counted_tokens == before_tokens + tokenizer.count(query) + 4, (
        "CCE token-count bridge does not include the pending query"
    )
    with tempfile.TemporaryDirectory(prefix="box-cce-smoke-") as cache_root:
        compacted = json.loads(
            box_cce.compact_json(
                json.dumps(messages, ensure_ascii=False),
                query,
                cache_root,
                budget=2048,
            )
        )
    combined = "\n".join(str(item.get("content", "")) for item in compacted)
    after_tokens = box_cce._count_messages(compacted)

    assert any(
        item.get("role") == "system" and system_prompt in item.get("content", "")
        for item in compacted
    ), "CCE dropped or altered the system prompt"
    assert "ORCHID-47" in combined, "CCE failed to preserve the older project decision"
    assert "LATEST-KEEP-19" in combined, "CCE failed to retain the latest exchange"
    assert "call_BUILD-77" in combined and "BUILD-77" in combined, "CCE dropped tool-call data"
    assert "No compiler available" in combined, "CCE dropped the exact tool result"
    assert "reference-only history" in combined, "CCE did not label preserved tool events"
    assert "/workspace/projects/indie/build/main.js" in combined, (
        "CCE dropped the attached artifact card path needed for follow-up editing"
    )
    assert after_tokens < before_tokens, (
        f"CCE did not compress: {before_tokens} -> {after_tokens} estimated tokens"
    )
    assert len(compacted) < len(messages), "CCE returned the uncompressed transcript"

    # Manual compaction must still run when the chosen auto threshold is above usage.
    with tempfile.TemporaryDirectory(prefix="box-cce-force-") as cache_root:
        forced = json.loads(
            box_cce.compact_json(
                json.dumps(messages, ensure_ascii=False),
                query,
                cache_root,
                budget=counted_tokens + 10_000,
                force=True,
            )
        )
    forced_tokens = box_cce._count_messages(forced) + tokenizer.count(query) + 4
    assert forced_tokens < counted_tokens, (
        f"manual force-compaction did not reduce context: {counted_tokens} -> {forced_tokens}"
    )
    assert "LATEST-KEEP-19" in "\n".join(str(item.get("content", "")) for item in forced), (
        "manual compaction dropped the newest exchange"
    )
    forced_combined = "\n".join(str(item.get("content", "")) for item in forced)
    assert "/workspace/projects/indie/build/main.js" in forced_combined, (
        "manual compaction dropped the attached artifact card path"
    )
    print(
        "CCE adapter verified:",
        f"{len(messages)} -> {len(compacted)} messages;",
        f"{before_tokens} -> {after_tokens} estimated tokens;",
        "tool-call and result records preserved",
    )


if __name__ == "__main__":
    main()
