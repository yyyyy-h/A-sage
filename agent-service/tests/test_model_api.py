import json
from uuid import uuid4

import pytest
from unittest.mock import Mock

from app.harness import Harness, Invocation
from fastapi.testclient import TestClient

from app.main import app
from app.provider import Completion, DeepSeekProvider, LlmUnavailable


def test_internal_model_gateway(monkeypatch):
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "gateway")
    headers = {"Authorization": "Bearer gateway", "X-Owner-Id": str(uuid4()),
               "X-Account-DeepSeek-Key": "test", "X-Account-DeepSeek-Model": "deepseek-flash"}
    url = "/internal/model/complete"
    body = {"system": "s", "user": "u"}
    calls = []

    def complete(self, system, user):
        calls.append((system, user))
        return Completion("ALLOW", 7, 2)

    def stream(self, system, user, on_delta):
        calls.append((system, user))
        on_delta("你好")
        if user == "fail":
            raise LlmUnavailable("private upstream details")
        return Completion("你好", 7, 2)

    monkeypatch.setattr(DeepSeekProvider, "complete", complete)
    monkeypatch.setattr(DeepSeekProvider, "stream_complete", stream)
    with TestClient(app) as client:
        assert client.post(url, json=body).status_code == 401
        assert client.post(url, headers=headers, json={**body, "tool": "undo"}).status_code == 422
        assert client.post(url, headers={**headers, "X-Account-DeepSeek-Model": "bad"}, json=body).status_code == 400
        usage = {"tokensIn": 7, "tokensOut": 2, "model": "deepseek-flash"}
        assert client.post(url, headers=headers, json=body).json() == {**usage, "text": "ALLOW"}
        for user, terminal in [("u", {"result": usage}), ("fail", {"error": True})]:
            result = client.post(url, headers=headers, json={**body, "user": user, "stream": True})
            assert [json.loads(line) for line in result.iter_lines()] == [{"delta": "你好"}, terminal]
        assert calls == [("s", "u"), ("s", "u"), ("s", "fail")]
        labels = client.post(url, headers=headers, json={**body, "system": "{{profile-dimensions-v1}}"})
        assert labels.status_code == 200
        system, user = calls.pop()
        assert user == "u" and "{{" not in system
        from app.memory_signal import DIMENSIONS
        assert all(key in system for key in DIMENSIONS)



def test_only_node_can_dispatch_a_bound_read_once():
    harness = Harness(Mock())
    run = Mock(return_value=([], {"status": "empty"}))
    for role in ("profile_analysis", "node"):
        harness.invocations.append(Invocation(role, "v1", "test", 0, 0, 0, 0, "ok", None, {}))
        with pytest.raises(PermissionError):
            harness.execute_tool("taskDelete", run)
        if role == "profile_analysis":
            with pytest.raises(PermissionError):
                harness.execute_tool("search_notes", run)
    run.assert_not_called()
    harness.execute_tool("search_notes", run)
    with pytest.raises(PermissionError):
        harness.execute_tool("web_search", run)
    run.assert_called_once()
    assert harness.invocations[-1].context["tool_call"]["status"] == "empty"
