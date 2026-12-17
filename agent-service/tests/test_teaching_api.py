import json
from dataclasses import asdict
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient

from app.main import app
from app.dialogue import DialogueRequest, Discussion, NodeUnderstanding
from app.provider import Completion, DeepSeekProvider
from app.teaching_api import require_store, run_dialogue


@pytest.mark.parametrize("thinking", [True, False])
@pytest.mark.parametrize("recall", [True, False])
def test_node_model_selection_sets_the_actual_provider_request(monkeypatch, thinking, recall):
    calls = []

    class Store:
        def save_dialogue_trace(self, *args):
            pass

    def post(url, **kwargs):
        payload = kwargs["json"]
        calls.append(payload)
        assert kwargs["headers"]["Authorization"] == "Bearer test-key"
        content = '{"matches":[]}' if recall and len(calls) == 1 else '{"answer":"故事从这儿开始。","local":{}}'
        return httpx.Response(200, request=httpx.Request("POST", url), json={"choices": [
            {"message": {"content": content}},
        ]})

    monkeypatch.setattr(httpx, "post", post)
    monkeypatch.setenv("LLM_API_KEY", "test-key")
    monkeypatch.setenv("LLM_MODEL", "deepseek-flash")
    req = DialogueRequest(text="继续讲故事",
                          previous=Discussion(originalQuestion="讲故事", situation="", tension="", outcome=""),
                          nodeModel={"model": "deepseek-v4-pro", "thinking": thinking,
                                     "temperature": 0.7, "reasoningEffort": "max"},
                          profilePool=[{"kind": "interest", "content": "编程"}] if recall else [])
    result = run_dialogue(req, uuid4(), Store())
    assert result.answer == "故事从这儿开始。"
    assert len(calls) == (2 if recall else 1)
    if recall:
        assert [call.role for call in result.usage] == ["profile_recall", "node"]
        assert calls[0]["model"] == "deepseek-flash"
        assert calls[0]["thinking"] == {"type": "disabled"}
        assert calls[0]["temperature"] == 0
    node_payload = calls[-1]
    assert node_payload["model"] == "deepseek-v4-pro"
    assert node_payload["thinking"] == {"type": "enabled" if thinking else "disabled"}
    if thinking:
        assert node_payload["reasoning_effort"] == "max"
        assert "temperature" not in node_payload
    else:
        assert node_payload["temperature"] == 0.7
        assert "reasoning_effort" not in node_payload


def test_explicit_node_correction_is_versioned_and_passed_only_to_node(monkeypatch):
    owner, conversation, scope = (uuid4() for _ in range(3))

    class Store:
        states = []

        def read_node_understanding(self, who, conv, node):
            assert (who, conv, node) == (owner, conversation, scope)
            return self.states[-1] if self.states else None

        def save_node_correction(self, who, conv, node, version, source, correction):
            assert (who, conv, node) == (owner, conversation, scope)
            self.states.append(NodeUnderstanding(version=version, source_message_id=source, correction=correction))
            return True

        def save_dialogue_trace(self, *args):
            pass

    class Model:
        model = "test"
        inputs = []
        correction = None
        change = None

        def complete(self, system, prompt):
            self.inputs.append(json.loads(prompt))
            return Completion(json.dumps({"answer": "继续讲当前卡点。", "local": {"confusion": "旧猜测"},
                                          "correction": self.correction, "change": self.change}))

    store, model = Store(), Model()
    monkeypatch.setattr(DeepSeekProvider, "from_env", lambda: model)
    previous = Discussion(originalQuestion="学线程", situation="", tension="", outcome="")

    def turn(text):
        return run_dialogue(DialogueRequest(text=text, previous=previous, conversationId=conversation,
                                            nodeScopeId=scope, sourceMessageId=uuid4()), owner, store)

    model.correction = {"evidence": "我懂共享变量，卡在可见性", "understood": "共享变量", "blocker": "可见性"}
    model.change = {"kind": "core_confusion", "evidence": "卡在可见性", "impact": "改讲可见性"}
    first = turn("我懂共享变量，卡在可见性。")
    assert first.nodeContext.confusion == "可见性"
    assert first.discussion == previous
    assert [call.role for call in first.usage] == ["node"]
    assert first.usage[0].context["node_understanding"]["saved_version"] == 1

    model.change = None
    model.correction = {"evidence": "我卡的是何时看见修改", "blocker": "修改何时可见"}
    second = turn("说具体点，我卡的是何时看见修改。")
    assert second.usage[0].context["node_understanding"]["saved_version"] == 2
    assert model.inputs[-1]["confirmed_understanding"]["version"] == 1

    model.correction = {"evidence": "我不懂线程", "blocker": "线程"}
    third = turn("能举个例子吗？")
    assert third.correction is None
    assert [call.role for call in third.usage] == ["node"]
    assert model.inputs[-1]["confirmed_understanding"]["correction"]["blocker"] == "修改何时可见"
    assert len(store.states) == 2


def test_gateway_saves_and_reads_only_the_requested_owner_and_session(monkeypatch):
    class Store:
        def __init__(self):
            self.rows = {}

        def save(self, owner, conversation, session, term, explanation, task):
            self.rows[owner, conversation, session, term] = (explanation, task)

        def read(self, owner, conversation, session, term):
            return self.rows.get((owner, conversation, session, term))

    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "test-gateway-token")
    store = Store()
    app.dependency_overrides[require_store] = lambda: store
    owner, other, conversation, session, term = (uuid4() for _ in range(5))
    url = f"/internal/teaching/scenes/{conversation}/{session}/{term}"
    headers = {"Authorization": "Bearer test-gateway-token", "X-Owner-Id": str(owner)}
    try:
        with TestClient(app) as client:
            assert client.put(url, json={"explanation": "讲解快照"}).status_code == 401
            scene = {"explanation": "讲解快照", "task": {
                "goal": "计数器", "why": "理解并发更新", "focus": "失败后重读", "nextUse": "重试循环"}}
            assert client.put(url, headers=headers, json=scene).status_code == 204
            assert client.get(url, headers=headers).json() == scene
            assert client.get(url, headers={**headers, "X-Owner-Id": str(other)}).status_code == 404
            other_session = f"/internal/teaching/scenes/{conversation}/{uuid4()}/{term}"
            assert client.get(other_session, headers=headers).status_code == 404
    finally:
        app.dependency_overrides.pop(require_store, None)


def test_gateway_keeps_adopted_plan_versions_immutable(monkeypatch):
    class Store:
        def __init__(self):
            self.rows = {}

        def save_plan(self, owner, conversation, session, version, plan):
            return self.rows.setdefault((owner, conversation, session, version), plan) == plan

        def read_plan(self, owner, conversation, session, version):
            return self.rows.get((owner, conversation, session, version))

    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "test-gateway-token")
    store = Store()
    monkeypatch.setitem(app.dependency_overrides, require_store, lambda: store)
    owner, other, conversation, session, first, second = (uuid4() for _ in range(6))
    base = f"/internal/teaching/plans/{conversation}/{session}"
    headers = {"Authorization": "Bearer test-gateway-token", "X-Owner-Id": str(owner)}
    plan = {"plan": {"goal": "计数器", "nodes": [{"name": "CAS", "focus": "原子更新"}]}}
    other_plan = {"plan": {"goal": "无锁队列", "nodes": [{"name": "CAS", "focus": "交换指针"}]}}
    with TestClient(app) as client:
        assert client.put(f"{base}/{first}", json=plan).status_code == 401
        assert client.get(f"{base}/{first}", headers=headers).status_code == 404
        assert client.put(f"{base}/{first}", headers=headers, json=plan).status_code == 204
        assert client.put(f"{base}/{first}", headers=headers, json=plan).status_code == 204
        assert client.put(f"{base}/{first}", headers=headers, json=other_plan).status_code == 409
        assert client.put(f"{base}/{second}", headers=headers, json=other_plan).status_code == 204
        assert client.get(f"{base}/{first}", headers=headers).json() == plan
        assert client.get(f"{base}/{second}", headers=headers).json() == other_plan
        assert client.get(f"{base}/{first}", headers={**headers, "X-Owner-Id": str(other)}).status_code == 404
        assert client.get(f"/internal/teaching/plans/{uuid4()}/{session}/{first}", headers=headers).status_code == 404


def test_dialogue_traces_are_tenant_scoped_and_exclude_prompt_text(monkeypatch):
    class Model:
        model = "test-model"

        def complete(self, system, prompt):
            if "上层规划 Agent" in system:
                return Completion('{"action":"answer","scope":"new","situation":"","tension":"","outcome":"",'
                                  '"intent":"","confusion":"","steps":[],"focus":"给出判断","evidence":"私人问题"}', 3, 5)
            return Completion('{"change":null,"answer":"回答","local":{"confusion":"","explanationTried":""}}', 8, 13)

        def stream_complete(self, system, prompt, on_delta):
            reply = self.complete(system, prompt)
            on_delta(reply.text)
            return reply

    class Store:
        rows = {}

        def save_dialogue_trace(self, owner, conversation, harness):
            self.rows[owner, harness.request_id] = {
                "requestId": harness.request_id, "outcome": harness.outcome,
                "invocations": [asdict(item) for item in harness.invocations],
            }

        def read_dialogue_trace(self, owner, request):
            return self.rows.get((owner, request))

    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "test-gateway-token")
    monkeypatch.setattr(DeepSeekProvider, "complete", lambda self, system, prompt: Model().complete(system, prompt))
    def stream_with_reasoning(self, system, prompt, on_delta, on_reasoning):
        on_reasoning("过程片段")
        return Model().stream_complete(system, prompt, on_delta)

    monkeypatch.setattr(DeepSeekProvider, "stream_complete", stream_with_reasoning)
    monkeypatch.setitem(app.dependency_overrides, require_store, Store)
    owner, other, request = (uuid4() for _ in range(3))
    url = "/internal/teaching/dialogue"
    headers = {"Authorization": "Bearer test-gateway-token", "X-Owner-Id": str(owner)}
    with TestClient(app) as client:
        assert client.post(url, json={"text": "私人问题"}).status_code == 401
        assert client.post(url, headers=headers, json={"text": "私人问题"}).status_code == 403
        assert client.post(f"{url}/stream", headers=headers, json={"text": "私人问题"}).status_code == 403
        headers.update({"X-Account-DeepSeek-Key": "fixture-deepseek-key", "X-Account-DeepSeek-Model": "deepseek-flash"})
        assert client.post(url, headers=headers, json={"text": "私人问题", "requestId": str(request)}).status_code == 200
        trace = client.get(f"{url}/traces/{request}", headers=headers)
        assert trace.status_code == 200
        assert [item["role"] for item in trace.json()["invocations"]] == ["node"]
        assert "私人问题" not in trace.text
        assert client.get(f"{url}/traces/{request}", headers={**headers, "X-Owner-Id": str(other)}).status_code == 404

        stream = client.post(f"{url}/stream", headers=headers, json={"text": "私人问题"})
        assert stream.status_code == 200
        context, node, reasoning, delta, done = map(json.loads, stream.text.splitlines())
        assert reasoning == {"reasoning": "过程片段"}
        assert "过程片段" not in json.dumps(done, ensure_ascii=False)
        assert delta == {"delta": "回答"}
        assert context == {"stage": "context:0:0"}
        assert node == {"stage": "node"}
        assert done["result"]["answer"] == "回答"
