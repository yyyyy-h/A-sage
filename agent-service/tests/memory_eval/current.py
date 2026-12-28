"""Offline replay of the current Java exports through both model input builders."""
import json
from queue import SimpleQueue

from app.prompts import render_system
from app.provider import Completion
from app.workspace_loop import run_workspace
from . import ablation as ab


class Capture:
    model = "offline"

    def __init__(self, reply):
        self.reply = reply
        self.requests = []

    def complete(self, system, user):
        assert "{{personal-evidence" not in system and "进谏与纠偏" in system
        self.requests.append(json.loads(user))
        return Completion(self.reply)


def run(name, prefix):
    template = ab.ROOT.parent / "src/main/resources/workspace-chief-chat.md"
    system = render_system(template.read_text(encoding="utf8"))
    selected = json.loads((ab.ROOT / f"adaptive-{name}.json").read_text(encoding="utf8"))
    events, cases = ab.rows(prefix + "events"), ab.rows(prefix + "gold")
    assert len(selected) == len(cases)
    hits = total = 0
    for q in cases:
        ids = selected[q["id"]]
        pool = {e["id"]: e for e in events if e.get("person") == q.get("person")}
        req = ab.make_request(q, pool, ids)
        hits += len(set(q["evidence"]).intersection(ids["stable"] + ids["recent"]))
        total += len(q["evidence"])
        chat, chief = Capture('{"answer":"收到"}'), Capture("收到")
        ab.respond(req, chat, context_search=lambda _: ([], {"status": "empty"}))
        run_workspace(chief, system, {"question": req.text, "confirmedProfile": req.userMemory,
                                      "recentStatus": req.recentStatus}, SimpleQueue(), "fixture", "fixture")
        for model, keys in ((chat, ("user_memory", "recent_status")), (chief, ("confirmedProfile", "recentStatus"))):
            [context] = model.requests
            for key, expected in zip(keys, (req.userMemory, req.recentStatus), strict=True):
                assert [r["content"] for r in context.get(key, [])] == [r["content"] for r in expected], q["id"]
    # Do not extend validity windows to recover expired events in the historical set.
    expected_hits, expected_total = (32, 32) if prefix else (52, 67)
    assert total == expected_total and hits >= expected_hits
    print(name, len(cases), "cases x 2, evidence", hits, "/", total)


if __name__ == "__main__":
    run("ablation", "")
    run("fresh", "fresh-")
