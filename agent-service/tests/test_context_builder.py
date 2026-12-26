import json

import pytest

from app import context_budget as budget


def test_budget_keeps_current_request_and_newest_turn(monkeypatch):
    assert budget.WINDOW == budget.INPUT_BUDGET + budget.OUTPUT_RESERVE == 320_000
    monkeypatch.setattr(budget, "_count", len)
    monkeypatch.setattr(budget, "INPUT_BUDGET", 600)
    data = {"question": "安排明天", "recentConversation": ["x" * 140] * 6 + ["最后一轮"],
            "confirmedProfile": ["A" * 500], "calendar": ["固定日程"], "tasks": [], "notes": []}
    raw = json.dumps(data, ensure_ascii=False)
    result, report = budget.prepare_gateway_input("prompt", raw, workspace=True)
    kept = json.loads(result)
    assert kept["calendar"] == data["calendar"] and kept["question"] == data["question"]
    assert kept["recentConversation"][-1] == "最后一轮"
    assert len(result) + 64 + len("prompt") <= 600
    assert report["sources"]["history"] == len(kept["recentConversation"])
    assert report["history_truncated"] and report["omitted"] > 0
    assert len(data["confirmedProfile"]) == 1
    with pytest.raises(ValueError):
        budget.prepare_gateway_input("prompt", raw, workspace=False)
    with pytest.raises(ValueError):
        budget.prepare_input("prompt", {"question": "x" * 1000})


def test_trace_only_contains_source_metadata():
    status = {"content": "私密内容", "observedOn": "2026-12-23", "preliminary": True,
              "noteTitle": "私密标题", "noteId": "id"}
    _, report = budget.prepare_input("prompt", {"recent_status": [status], "user_memory": ["私密偏好"]})
    assert report["sources"] == {"status": 1, "profile": 1}
    assert report["observations"] == [{"date": "2026-12-23", "source": "笔记", "preliminary": True}]
    assert "私密" not in str(report)
