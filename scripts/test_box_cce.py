#!/usr/bin/env python3
"""End-to-end smoke test for Boxmeta's pinned CCE Python adapter."""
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
    messages: list[dict[str, str]] = [
        {"role": "system", "content": system_prompt},
        {"role": "user", "content": "Record the deployment export profile decision."},
        {
            "role": "assistant",
            "content": "The locked deployment export profile is ORCHID-47. Preserve that exact identifier.",
        },
    ]
    filler = (
        "Routine offline build validation, UI state review, and model loading notes. "
        "No change to the selected runtime, package layout, or application behavior. "
    )
    for index in range(54):
        messages.append({"role": "user", "content": f"Status update {index}: " + filler * 5})
        messages.append({"role": "assistant", "content": f"Status {index} saved. " + filler * 5})
    messages.extend(
        [
            {"role": "user", "content": "This newest turn must remain available: LATEST-KEEP-19."},
            {"role": "assistant", "content": "Confirmed. LATEST-KEEP-19 is the current checkpoint."},
        ]
    )

    before_tokens = tokenizer.count_messages(messages)
    with tempfile.TemporaryDirectory(prefix="box-cce-smoke-") as cache_root:
        compacted = json.loads(
            box_cce.compact_json(
                json.dumps(messages, ensure_ascii=False),
                "What deployment export profile was selected?",
                cache_root,
                budget=768,
            )
        )

    combined = "\n".join(str(item.get("content", "")) for item in compacted)
    after_tokens = tokenizer.count_messages(compacted)
    assert any(
        item.get("role") == "system" and system_prompt in item.get("content", "")
        for item in compacted
    ), "CCE dropped or altered the system prompt"
    assert "ORCHID-47" in combined, "CCE failed to retrieve the older project decision"
    assert "LATEST-KEEP-19" in combined, "CCE failed to retain the latest exchange"
    assert after_tokens < before_tokens, (
        f"CCE did not compress: {before_tokens} -> {after_tokens} estimated tokens"
    )
    assert len(compacted) < len(messages), "CCE returned the uncompressed transcript"
    print(
        "CCE adapter verified:",
        f"{len(messages)} -> {len(compacted)} messages;",
        f"{before_tokens} -> {after_tokens} estimated tokens",
    )


if __name__ == "__main__":
    main()
