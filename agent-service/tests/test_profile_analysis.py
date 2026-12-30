import json
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from app.main import app
from app.profile_analysis import DialogueAnalysisRequest, analyze_dialogue
from app.provider import Completion, DeepSeekProvider


def test_background_analysis_preserves_valid_evidence_and_counts_rejections():
    source, prior_message, prior_observation = (str(uuid4()) for _ in range(3))
    current_quote = "先口述第一句，我就接着写完了"
    prior_quote = "一想到要写整篇就一直拖着"
    recent_quote = "改好这一段，今晚没那么焦虑了"
    request = DialogueAnalysisRequest(
        text=f"{current_quote}。{recent_quote}。", sourceMessageId=source,
        profileSources=[{"id": prior_message, "text": prior_quote}],
        recentStatus=[{"memoryId": prior_observation, "preliminary": True, "kind": "recent"}],
    )
    tendency = {
        "kind": "tendency", "basis": "contextual_pattern", "content": "这次写作先口述一句后顺利开始",
        "evidence": current_quote,
        "inference": {"topic": "写作怎么开始", "supporting": [{"messageId": prior_message, "quote": prior_quote}]},
    }
    status = {
        "kind": "recent", "basis": "self_statement", "content": "今晚焦虑减轻",
        "evidence": recent_quote, "revises": prior_observation,
    }

    class Model:
        model = "test"

        def complete(self, system, user):
            assert "后台画像 Agent" in system
            assert json.loads(user)["sourceMessageId"] == source
            unsupported = {**tendency, "inference": {**tendency["inference"], "supporting": [
                {"messageId": str(uuid4()), "quote": prior_quote},
            ]}}
            return Completion(json.dumps({"memorySignals": [
                tendency, status, unsupported, {**status, "evidence": "没有说过的原话"},
            ]}))

    result = analyze_dialogue(request, Model())
    assert [signal.kind for signal in result.memorySignals] == ["tendency", "recent"]
    assert result.memorySignals[0].inference.supporting[0].quote == prior_quote
    assert str(result.memorySignals[1].revises) == prior_observation
    assert result.diagnostics.model_dump() == {
        "proposed": 4, "accepted": 2, "rejected": 2,
        "reasons": {"supporting_quote": 1, "current_quote": 1},
    }


@pytest.mark.parametrize(("source", "payload", "result_field"), [
    ("dialogue", {"text": "这次先讲个例子", "sourceMessageId": str(uuid4())}, "memorySignals"),
    ("note", {"title": "概念抄录", "body": "线程是调度执行的基本单位。", "bodyFormat": "markdown",
              "noteDate": "2026-12-08", "savedDate": "2026-12-08", "previous": []}, "entries"),
])
def test_profile_analysis_endpoints_require_gateway_and_account_key(monkeypatch, source, payload, result_field):
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "fake-gateway-token")
    calls = []

    def complete(self, system, user):
        calls.append(self.api_key)
        assert "后台画像 Agent" in system
        return Completion(json.dumps({result_field: []}))

    monkeypatch.setattr(DeepSeekProvider, "complete", complete)
    headers = {"X-Owner-Id": str(uuid4())}
    url = f"/internal/profile-analysis/{source}"
    with TestClient(app) as client:
        assert client.post(url, headers=headers, json=payload).status_code == 401
        headers["Authorization"] = "Bearer fake-gateway-token"
        assert client.post(url, headers=headers, json=payload).status_code == 403
        headers["X-Account-DeepSeek-Key"] = "fake-account-key"
        headers["X-Account-DeepSeek-Model"] = "deepseek-flash"
        response = client.post(url, headers=headers, json=payload)
    assert response.status_code == 200
    assert response.json()[result_field] == []
    assert calls == ["fake-account-key"]


def test_verified_self_statement_wins_without_promoting_a_clue():
    request = DialogueAnalysisRequest(text="今晚恢复学习了", sourceMessageId=uuid4())
    clue = dict(kind="recent", basis="contextual_clue", content="晚上  学习。", evidence="恢复学习")
    statement = dict(clue, basis="self_statement", content="晚上 学习", evidence=request.text)

    class Model:
        model = "test"

        def complete(self, system, user):
            return Completion(json.dumps({"memorySignals": [clue, statement, dict(statement, evidence="编造的")] }))

    result = analyze_dialogue(request, Model())
    assert result.diagnostics.reasons == {"current_quote": 1, "duplicate": 1}
    assert len(result.memorySignals) == 1
    assert result.memorySignals[0].basis == "self_statement"
    assert result.memorySignals[0].evidence == request.text


@pytest.mark.parametrize("approval,expected", [([0], [0]), ([], []), ([True], []), ([1], [])])
def test_pattern_review(approval, expected):
    history = [{"id": str(uuid4()), "text": text} for text in ("周一先打样", "周二先做原型")]
    req = DialogueAnalysisRequest(text="今天先画草图", sourceMessageId=str(uuid4()), profileSources=history)

    class Model:
        model = "test"

        def complete(self, system, user):
            if "candidates" in json.loads(user):
                return Completion(json.dumps({"stable": approval}))
            return Completion(json.dumps({"memorySignals": [{
                "kind": "tendency", "basis": "contextual_pattern", "content": "设计时先打样",
                "evidence": req.text, "inference": {"topic": "设计习惯", "supporting": [
                    {"messageId": h["id"], "quote": h["text"]} for h in history]}}]}))

    result = analyze_dialogue(req, Model())
    assert len(result.memorySignals) == 1
    assert result.stableIndices == expected
    assert result.reviewStatus == ("completed" if not approval or type(approval[0]) is int and approval == [0] else "failed")


@pytest.mark.parametrize("keys,expected", [
    (["decisions", "relationships"], ["decisions", "relationships"]),
    (["communication", "communication"], ["communication"]),
    (["goals", "unknown"], []),
    (["habits", "decisions", "goals"], []),
    ([], []),
])
def test_semantic_dimensions_do_not_invalidate_evidence(keys, expected):
    from app.profile_analysis import MemorySignal
    from app.note_memory import Signal
    fields = dict(kind="preference", content="喜欢直接说明", evidence="直接说明", dimensions=keys)
    assert MemorySignal(**fields, basis="self_statement").dimensions == expected
    assert Signal(**fields, topic="表达", observedOn="2026-12-30").dimensions == expected
