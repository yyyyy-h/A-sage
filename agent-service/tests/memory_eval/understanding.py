"""Opt-in controlled-context evaluation of the general dialogue path."""
import json
import os
from datetime import datetime
from pathlib import Path

from app.dialogue import DialogueRequest, respond
from app.provider import DeepSeekProvider
from app.prompts import GENERAL_VERSION


def read(name):
    return [json.loads(line) for line in Path(__file__).with_name(name + ".jsonl").read_text(
        encoding="utf-8").splitlines()]


def request(case, events):
    cutoff = datetime.fromisoformat(case["at"])
    visible = [e for e in events if e["visible"] is True and datetime.fromisoformat(e["at"]) < cutoff]
    required = set(case["evidence"])
    if not required <= {e["id"] for e in visible}:
        raise ValueError("Unavailable evidence")
    # Add nearby distractions without disclosing which evidence the rubric requires.
    selected = required | {e["id"] for e in visible[-4:]}
    memory = [{"observedOn": e["at"][:10], "content": e["content"], "source": e["source"]}
              for e in visible if e["id"] in selected]
    return DialogueRequest(general=True, text=case["query"], userMemory=memory,
                           localDate=cutoff.date(), timeZone="Asia/Shanghai")


def main():
    provider = DeepSeekProvider(os.environ["LLM_API_KEY"], os.getenv("LLM_MODEL", "deepseek-flash"))
    events = read("events")
    errors = 0
    for q in read("gold"):
        row = dict(id=q["id"], model=provider.model, prompt=GENERAL_VERSION)
        try:
            row["answer"] = respond(request(q, events), provider).answer
        except Exception as exc:
            import traceback
            frame = traceback.extract_tb(exc.__traceback__)[-1]
            row["location"] = f"{Path(frame.filename).name}:{frame.lineno}"
            errors += 1
            row["error"] = type(exc).__name__
        print(json.dumps(row, ensure_ascii=False), flush=True)
        if errors >= 2 and row.get("error") not in (None, "ValueError", "ValidationError"):
            break
    if errors:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
