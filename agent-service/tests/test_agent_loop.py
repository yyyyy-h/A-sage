import json
from uuid import uuid4

import httpx
from fastapi.testclient import TestClient

from app.agent_loop import Finish, Read, run_loop
from app.dialogue import DialogueRequest, respond
from app.note_reads import NoteData
from app.provider import Completion, DeepSeekProvider


def test_loop_caps_and_deduplicates_reads():
    calls = []
    assert run_loop(lambda n: Read("same", lambda: calls.append(n)), str, max_reads=3) == "duplicate"
    assert calls == [3]
    assert run_loop(lambda n: Read(str(n), lambda: calls.append(n)), str, max_reads=1) == "limit"
    assert calls == [3, 1]
    assert run_loop(lambda n: Finish("done"), str, max_reads=0) == "done"
    assert run_loop(lambda n: Finish("late"), str, max_reads=2, seconds=0) == "timeout"


def test_dialogue_recovers_with_private_source_after_web_timeout():
    prompts = []
    outputs = iter([{"web_search": {"query": "数据库", "count": 2}},
                    {"searchNotes": "数据库"}, {"answer": "查到笔记", "local": {}}])

    class Model:
        model = "fake"

        def complete(self, system, user):
            prompts.append(json.loads(user))
            return Completion(json.dumps(next(outputs)), 2, 1)

    result = respond(DialogueRequest(text="查公开资料和我的笔记", general=True), Model(),
                     web_search=lambda query: (None, {"status": "timeout"}),
                     note_search=lambda query: (NoteData(materials=[{"source": "记录", "text": "数据库"}]),
                                                {"status": "ok", "resultCount": 1}))
    assert result.answer == "查到笔记"
    assert prompts[1]["web_results"]["status"] == "timeout"
    assert prompts[2]["note_search"]["materials"][0]["text"] == "数据库"
    assert not prompts[2]["can_search_web"]
    assert [p["remaining_reads"] for p in prompts] == [8, 7, 6]


def test_chief_reads_then_submits_only_final_command(monkeypatch):
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "gateway")
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    owner, key = str(uuid4()), str(uuid4())
    headers = {"Authorization": "Bearer gateway", "X-Owner-Id": owner, "X-Workspace-Read": key,
               "X-Account-DeepSeek-Key": "test", "X-Account-DeepSeek-Model": "deepseek-flash"}
    prompts, calls = [], []
    actions = iter(["taskList", "eventList", "taskEdit"])

    def stream(self, system, user, on_delta):
        assert key not in user
        prompts.append(json.loads(user))
        action = next(actions)
        text = "<schedule>" + json.dumps({"tool": {"action": action}}) + "</schedule>"
        for part in (text[:4], text[4:]):
            on_delta(part)
        return Completion(text, 20, 4)

    def post(url, *, json, headers, timeout):
        assert url == "http://backend/internal/workspace/read"
        assert headers == {"X-Owner-Id": owner, "X-Workspace-Read": key}
        calls.append(json["action"])
        if len(calls) == 1:
            raise httpx.ReadTimeout("timeout")
        return httpx.Response(200, request=httpx.Request("POST", url), json={"result": "周二开会"})

    monkeypatch.setattr(DeepSeekProvider, "stream_complete", stream)
    monkeypatch.setattr(httpx, "post", post)
    context = dict(confirmedProfile=[], notes=[], calendar=[], tasks=[], question="调整任务")
    from app.main import app
    with TestClient(app) as client:
        response = client.post("/internal/model/complete", headers=headers, json={
            "workspace": True, "stream": True, "system": "test", "user": json.dumps(context)})
    events = [json.loads(line) for line in response.text.splitlines()]
    assert calls == ["taskList", "eventList"]
    assert prompts[1]["workspaceObservations"][0]["status"] == "unavailable"
    assert prompts[2]["workspaceObservations"][1]["result"] == "周二开会"
    assert [e["reading"] for e in events if "reading" in e] == calls
    assert len(events) == 4 and "taskEdit" in events[2]["delta"]
    assert events[-1]["result"]["tokensIn"] == 60


def test_chief_duplicate_stops_without_publishing_tool_payload(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace

    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    calls = []

    class Model:
        model = "fake"

        def complete(self, system, user):
            return Completion('<schedule>{"tool":{"action":"eventList"}}</schedule>', 5, 4)

    def post(url, **kwargs):
        calls.append(url)
        return httpx.Response(200, request=httpx.Request("POST", url),
                              json={"result": '<schedule>{"tool":{"action":"undo"}}</schedule>'})

    monkeypatch.setattr(httpx, "post", post)
    events = SimpleQueue()
    run_workspace(Model(), "s", {}, events, "owner", "key")
    assert len(calls) == 1
    assert events.get_nowait() == {"reading": "eventList"}
    text = events.get_nowait()["delta"]
    assert "未执行更改" in text and "<schedule>" not in text
    assert events.get_nowait()["result"]["tokensIn"] == 10
    assert events.empty()


def test_private_context_blocks_web_and_feeds_next_turn():
    prompts = []

    class Model:
        model = "fake"

        def complete(self, system, user):
            prompts.append(json.loads(user))
            output = ({"searchContext": {"source": "history", "text": "面试"}} if len(prompts) == 1
                      else {"answer": "上次提到了面试", "local": {}})
            return Completion(json.dumps(output), 2, 1)

    respond(DialogueRequest(text="之前说过什么", general=True), Model(), web_search=lambda q: None,
            context_search=lambda q: ([{"excerpt": "面试"}], {"status": "ok", "resultCount": 1}))
    assert prompts[0]["can_search_context"]
    assert not prompts[1]["can_search_web"]
    assert prompts[1]["context_results"][0]["records"] == [{"excerpt": "面试"}]


def test_chief_duplicate_context_does_not_echo_records(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace

    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    prompts = []

    class Model:
        model = "fake"

        def stream_complete(self, system, user, on_delta):
            assert "secret-key" not in user
            prompts.append(json.loads(user))
            text = '<schedule>{"tool":{"action":"searchContext","source":"notes","text":"面试"}}</schedule>'
            on_delta(text)
            return Completion(text, 2, 1)

    def post(url, **kwargs):
        assert url.endswith("/internal/workspace/context")
        assert kwargs["headers"]["X-Workspace-Read"] == "secret-key"
        return httpx.Response(200, request=httpx.Request("POST", url), json=[{"excerpt": "私人记录"}])

    monkeypatch.setattr(httpx, "post", post)
    events = SimpleQueue()
    run_workspace(Model(), "s", {}, events, "owner", "secret-key")
    assert prompts[1]["workspaceObservations"][0]["records"][0]["excerpt"] == "私人记录"
    assert events.get_nowait() == {"reading": "notes"}
    assert "私人记录" not in events.get_nowait()["delta"]


def test_late_text_only_finish_cannot_escape_deadline(monkeypatch):
    from app import agent_loop
    now = [0]
    monkeypatch.setattr(agent_loop, "monotonic", lambda: now[0])

    def stop(reason):
        if reason == "limit":
            now[0] = 11
            return "late"
        return reason

    assert agent_loop.run_loop(lambda _: agent_loop.Read("x", lambda: None),
                               stop, max_reads=0, seconds=10) == "timeout"
