"""Offline fixture integrity only. No model or production data access."""
import json
from datetime import datetime
from pathlib import Path


def read(name):
    return [json.loads(line) for line in Path(__file__).with_name(name).read_text(
        encoding="utf-8").splitlines()]


EVENTS = read("events.jsonl")
GOLD = read("gold.jsonl")


def replay(case):
    cutoff = datetime.fromisoformat(case["at"])
    return {
        "at": case["at"],
        "query": case["query"],
        "events": [{k: row[k] for k in ("id", "at", "source", "content")}
                   for row in EVENTS if row["visible"] is True
                   and datetime.fromisoformat(row["at"]) < cutoff],
    }


def test_history():
    assert len({e["id"] for e in EVENTS}) == len(EVENTS)
    times = [datetime.fromisoformat(e["at"]) for e in EVENTS]
    assert all(t.tzinfo for t in times) and times == sorted(times)
    assert {e["source"] for e in EVENTS} == {"chat", "chief", "note", "execution", "review"}
    assert all(type(e["visible"]) is bool and e["content"].strip() for e in EVENTS)


def test_answer_key():
    assert len({q["id"] for q in GOLD}) == len(GOLD)
    assert {q["level"] for q in GOLD} == set(range(1, 6))
    assert {q["dimension"] for q in GOLD} == {
        "goals", "habits", "relationships", "communication", "circumstances", "emotions", "decisions"}
    assert {q["action"] for q in GOLD if q["level"] == 5} == {
        "challenge", "revise", "support", "withhold"}
    for q in GOLD:
        ids = {e["id"] for e in replay(q)["events"]}
        assert q["evidence"] and set(q["evidence"]) <= ids, q["id"]
        assert all(q[k].strip() for k in ("query", "expect", "avoid"))


def test_replay_isolation():
    cases = {q["id"]: replay(q) for q in GOLD}
    before, after = cases["Q19"], cases["Q20"]
    assert before["query"] == after["query"]
    assert set(before) == {"at", "query", "events"}
    assert before["events"] == after["events"][:-1]
    assert after["events"][-1]["id"] == 27
    assert all(e["id"] != 20 for case in cases.values() for e in case["events"])
    assert [e["id"] for e in cases["Q3"]["events"]][-2:] == [7, 8]
