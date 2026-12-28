"""Opt-in synthetic extraction probe. No production storage or chat history."""
import json
import os
import re
from datetime import date
from pathlib import Path
from uuid import UUID

from app.note_memory import NoteMemoryRequest, extract
from app.profile_analysis import DialogueAnalysisRequest, analyze_dialogue
from app.provider import DeepSeekProvider

# Required concepts within a single observation, or a negative control.
PROBES = {
    3: ("疲|累|烦|睡", "recent"),
    4: ("(?=.*直)(?=.*例|.*具体|.*事实)", None),
    10: ("(?=.*上午)(?=.*调灯|.*进场)", ("recent", "constraint")),
    12: ("attributed", None),
    18: ("(?=.*上午|.*早上)(?=.*画图|.*绘图)", None),
    26: ("紧张|焦虑|不安", "recent"),
    27: ("(?=.*预算)(?=.*紧张|.*数量|.*回复)", "recent"),
    30: (None, None),
    31: ("(?=.*巡演)(?=.*晚上|.*晚间)", "recent"),
    33: ("(?=.*上午|.*早上)(?=.*画图|.*绘图)", None),
}


def propose(event, provider):
    if not event["visible"]:
        raise ValueError("Not visible")
    text = event["content"]
    if event["source"] == "note":
        day = date.fromisoformat(event["at"][:10])
        request = NoteMemoryRequest(title="", body=text, bodyFormat="markdown",
                                    noteDate=day, savedDate=day, previous=[])
        return extract(request, provider).entries
    if event["source"] != "chat":
        raise ValueError("Unsupported source")
    request = DialogueAnalysisRequest(text=text, sourceMessageId=UUID(int=event["id"]))
    return analyze_dialogue(request, provider).memorySignals


def matches(probe, signals):
    pattern, kind = probe
    if pattern == "attributed":
        return all(s.kind == "recent" and "导演" in s.content
                   and re.search("未认同|没.{0,6}认同|不认同|未表态|未表示|否认", s.content)
                   for s in signals)
    if pattern is None:
        return not signals
    allowed = (kind,) if isinstance(kind, str) else kind
    return any((not allowed or s.kind in allowed) and re.search(pattern, s.content) for s in signals)


def main():
    provider = DeepSeekProvider(os.environ["LLM_API_KEY"], os.getenv("LLM_MODEL", "deepseek-flash"))
    events = {e["id"]: e for e in map(json.loads, Path(__file__).with_name(
        "events.jsonl").read_text(encoding="utf8").splitlines())}
    passed = errors = 0
    print(provider.model)
    for i, probe in PROBES.items():
        try:
            signals = propose(events[i], provider)
        except Exception as exc:
            print(i, "ERROR", type(exc).__name__)
            errors += 1
            if errors >= 2:
                break
            continue
        hit = matches(probe, signals)
        passed += int(hit)
        print(i, "HIT" if hit else "MISS", [(s.kind, s.content) for s in signals])
    print("matches", passed, "/", len(PROBES), "errors", errors)
    if errors:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
