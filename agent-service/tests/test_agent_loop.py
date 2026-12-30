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


def test_dialogue_recovers_with_private_source_after_web_timeout(monkeypatch):
    lease = str(uuid4())
    saved = []
    ledger = []
    monkeypatch.setattr("app.agent_loop._event", lambda key, id, phase, **kw: ledger.append((id,phase)))
    monkeypatch.setattr("app.agent_loop._persist", lambda key, data: saved.append((key,data["reads"])))
    prompts = []
    outputs = iter([{"web_search": {"query": "数据库", "count": 2}},
                    {"searchNotes": "数据库"}, {"answer": "查到笔记", "local": {}}])

    class Model:
        model = "fake"

        def complete(self, system, user):
            prompts.append(json.loads(user))
            return Completion(json.dumps(next(outputs)), 2, 1)

    result = respond(DialogueRequest(text="查公开资料和我的笔记", general=True, graph_run=lease+"/"), Model(),
                     web_search=lambda query: (None, {"status": "timeout"}),
                     note_search=lambda query: (NoteData(materials=[{"source": "记录", "text": "数据库"}]),
                                                {"status": "ok", "resultCount": 1}))
    assert saved == [(lease,39),(lease,38)]
    assert [phase for _,phase in ledger] == ["begin","done","begin","done"]
    assert ledger[0][0] == ledger[1][0] != ledger[2][0] == ledger[3][0]
    assert all(lease not in json.dumps(prompt) for prompt in prompts)
    assert result.answer == "查到笔记"
    assert prompts[1]["web_results"]["status"] == "timeout"
    assert prompts[2]["note_search"]["materials"][0]["text"] == "数据库"
    assert not prompts[2]["can_search_web"]
    assert [p["remaining_reads"] for p in prompts] == [40, 39, 38]


def test_chief_reads_then_submits_only_final_command(monkeypatch):
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "gateway")
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    owner, key = str(uuid4()), str(uuid4())
    headers = {"Authorization": "Bearer gateway", "X-Owner-Id": owner, "X-Workspace-Read": key,
               "X-Account-DeepSeek-Key": "test", "X-Account-DeepSeek-Model": "deepseek-flash"}
    lease = str(uuid4())
    headers["X-Graph-Run"] = lease + "/"
    saved = []
    prompts, calls = [], []
    actions = iter(["taskList", "eventList", "taskEdit"])

    def stream(self, system, user, on_delta):
        assert lease not in user
        assert key not in user
        prompts.append(json.loads(user))
        action = next(actions)
        text = "<schedule>" + json.dumps({"tool": {"action": action}}) + "</schedule>"
        for part in (text[:4], text[4:]):
            on_delta(part)
        return Completion(text, 20, 4)

    def post(url, *, json, headers, timeout):
        if url == "http://backend/internal/workspace/trace":
            return httpx.Response(200,request=httpx.Request("POST",url))
        if url == "http://backend/internal/workspace/tool-call":
            assert headers == {"X-Graph-Lease":lease}
            return httpx.Response(200,request=httpx.Request("POST",url),json={})
        if url == "http://backend/internal/workspace/checkpoint":
            assert headers == {"X-Graph-Lease":lease}
            saved.append(json["reads"])
            return httpx.Response(200,request=httpx.Request("POST",url))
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
    assert calls == ["taskList", "taskList", "eventList"]
    assert prompts[1]["workspaceObservations"][0]["status"] == "unavailable"
    assert prompts[1]["workspaceObservations"][1]["status"] == "ok"
    assert prompts[2]["workspaceObservations"][2]["result"] == "周二开会"
    assert [e["reading"] for e in events if "reading" in e] == calls
    assert saved == [39, 38, 37]  # timeout, retry, second query
    assert len(events) == 5 and "taskEdit" in events[3]["delta"]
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


def test_on_demand_planning_continues_after_empty_calendar(monkeypatch):
    monkeypatch.setenv("TEACHING_SCENE_TOKEN", "gateway")
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    owner, key = str(uuid4()), str(uuid4())
    headers = {"Authorization": "Bearer gateway", "X-Owner-Id": owner, "X-Workspace-Read": key,
               "X-Account-DeepSeek-Key": "test", "X-Account-DeepSeek-Model": "deepseek-flash"}
    from app.main import app

    def post(url, **kwargs):
        assert kwargs["json"]["action"] == "eventList"
        return httpx.Response(200, request=httpx.Request("POST", url), json={"result": "没有找到匹配的日程。"})

    def stream(self, system, user, on_delta):
        data = json.loads(user)
        if not data["workspaceObservations"]:
            parts = ["先核对日程。<sch", 'edule>{"tool":{"action":"eventList"},"intent":null}</schedule>']
        else:
            assert data["workspaceObservations"][0]["result"] == "没有找到匹配的日程。"
            parts = ["上班时间是几点到几点？"]
        for part in parts:
            on_delta(part)
        return Completion("".join(parts), 10, 4)

    monkeypatch.setattr(DeepSeekProvider, "stream_complete", stream)
    monkeypatch.setattr(httpx, "post", post)
    with TestClient(app) as client:
        for question in ("给我安排明天", "帮我安排一下，今天的日程"):
            response = client.post("/internal/model/complete", headers=headers, json={
                "workspace": True, "stream": True, "system": "test",
                "user": json.dumps({"memoryScope": "ON_DEMAND", "question": question})})
            events = [json.loads(line) for line in response.text.splitlines()]
            assert [e["reading"] for e in events if "reading" in e] == ["eventList"]
            assert "".join(e.get("delta", "") for e in events) == "上班时间是几点到几点？"

def test_workspace_protocol_repair_and_bound_snapshot(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace

    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    day = "2026-12-30"
    draft = '<schedule>{"day":"2026-12-30","contents":{"blocks":[]}}</schedule>'
    observed = []

    class Model:
        model = "fake"

        def complete(self, system, user):
            observed.append(json.loads(user))
            return Completion(next(self.steps), 1, 1)

    def post(url, **kwargs):
        assert kwargs["json"] == {"action": "eventList", "from": day}
        return httpx.Response(200, request=httpx.Request("POST", url), json={
            "result": "空", "planningDay": day, "dayView": {"draft": None, "calendar": []}})

    monkeypatch.setattr(httpx, "post", post)
    model = Model()
    model.steps = iter(['已执行。<｜｜DSML｜｜ calls>', draft, draft])
    events = SimpleQueue()
    run_workspace(model, "s", {"planningDays": [day]}, events, "owner", "key")
    assert "protocolCorrection" in observed[1]
    assert observed[2]["dayPlans"][day]["calendar"] == []
    assert events.get()["reading"] == "eventList"
    assert events.get()["delta"] == draft

    model.steps = iter(["<schedule>{", '<schedule>{"tool":{"action":"undo"}}</schedule>'])
    events = SimpleQueue()
    run_workspace(model, "s", {}, events, "owner", "key")
    assert "未执行更改" in events.get()["delta"]
    assert events.get()["result"]["disposition"] == "failed"


def test_turn_deadline_is_local_and_limits_io(monkeypatch):
    from app import agent_loop
    clock = [1]
    monkeypatch.setattr(agent_loop, "monotonic", lambda: clock[0])

    def decide(remaining):
        assert agent_loop.io_timeout(30) == 4
        clock[0] += 5
        return Finish(agent_loop.io_timeout(30))

    assert run_loop(decide, str, max_reads=1, seconds=4) == "timeout"
    assert agent_loop.io_timeout(30) == 30


def test_empty_calendar_echo_gets_one_more_decision(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    monkeypatch.setattr(httpx, "post", lambda url, **kw: httpx.Response(
        200, request=httpx.Request("POST", url), json={"result": "没有找到匹配的日程。"}))

    class Model:
        model = "fake"
        steps = iter(['<schedule>{"tool":{"action":"eventList"}}</schedule>',
                      "没有找到匹配的日程。", "明天几点上班？"])

        def complete(self, system, user):
            return Completion(next(self.steps))

    events = SimpleQueue()
    run_workspace(Model(), "s", {"question": "给我安排明天"}, events, "owner", "key")
    assert events.get()["reading"] == "eventList"
    assert events.get()["delta"] == "明天几点上班？"


def test_batched_reads_dedup_then_dependent_query(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace

    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    calls = []
    def post(url, **kwargs):
        calls.append(kwargs["json"])
        return httpx.Response(200, request=httpx.Request("POST", url), json={"result": "报告"})
    monkeypatch.setattr(httpx, "post", post)

    class Model:
        model = "fake"
        def complete(self, system, user):
            data = json.loads(user)
            count = len(data["workspaceObservations"])
            if not count:
                return Completion('<schedule>{"reads":[{"action":"taskList"},{"action":"eventList"},{"action":"taskList","from":null}]}</schedule>')
            if count == 2:
                assert data["remainingReads"] == 38
                return Completion('<schedule>{"tool":{"action":"eventList","title":"报告"}}</schedule>')
            assert count == 3
            return Completion("已核对三组资料")

    events = SimpleQueue()
    run_workspace(Model(), "s", {}, events, "owner", "key")
    assert calls == [{"action": "taskList"}, {"action": "eventList"}, {"action": "eventList", "title": "报告"}]
    assert [events.get()["reading"] for _ in range(3)] == [c["action"] for c in calls]
    assert events.get()["delta"] == "已核对三组资料"


def test_mixed_read_write_never_runs_subset(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace

    class Model:
        model = "fake"
        def complete(self, system, user):
            return Completion('<schedule>{"reads":[{"action":"eventList"},{"action":"taskDelete"}]}</schedule>')

    events = SimpleQueue()
    run_workspace(Model(), "s", {}, events, "owner", "key")
    assert "未执行" in events.get()["delta"]
    assert events.get()["result"]["disposition"] == "failed"


def test_interrupted_model_stream_only_retries_private_output():
    from app.provider import InterruptedStream, call_model
    import pytest

    class Model:
        attempts = 0
        def stream_complete(self, system, user, on_delta):
            self.attempts += 1
            if self.attempts == 1:
                on_delta("partial")
                raise InterruptedStream()
            return Completion("complete")

    for buffered in (False, True):
        model = Model()
        def decide(remaining):
            return Finish(call_model(model, "", "", on_delta=lambda _: None, buffered=buffered).text)
        if buffered:
            assert run_loop(decide, str, max_reads=1) == "complete"
            assert model.attempts == 2
        else:
            with pytest.raises(InterruptedStream):
                run_loop(decide, str, max_reads=1)
            assert model.attempts == 1


def test_submit_observation_allows_fresh_read_but_no_second_write(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    calls = []
    def post(url, **kwargs):
        calls.append(url.split("/")[-1])
        if calls[-1] == "submit":
            assert kwargs["headers"]["X-Workspace-Write"] == "one-shot"
            result = {"status": "APPLIED", "receipt": "已创建报告"}
        else:
            result = {"result": "空" if len(calls) == 1 else "报告"}
        return httpx.Response(200, request=httpx.Request("POST", url), json=result)
    monkeypatch.setattr(httpx, "post", post)

    class Model:
        model = "fake"
        def complete(self, system, user):
            assert "one-shot" not in user
            data = json.loads(user)
            if len(calls) >= 2:
                assert data["writeReceipt"]["status"] == "APPLIED"
            if len(calls) == 3:
                assert data["workspaceObservations"][-1]["result"] == "报告"
            if len(calls) in (0, 2):
                return Completion('<schedule>{"tool":{"action":"taskList"}}</schedule>')
            return Completion('<schedule>{"tool":{"action":"taskAdd","title":"报告"}}</schedule>')

    events = SimpleQueue()
    run_workspace(Model(), "s", {}, events, "owner", "key", "one-shot")
    assert calls == ["read", "submit", "read"]
    assert all("delta" not in events.get() for _ in range(events.qsize()))


def test_submit_rejection_is_visible_to_model(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    monkeypatch.setattr(httpx, "post", lambda url, **kw: httpx.Response(
        200, request=httpx.Request("POST", url), json={"status":"REJECTED", "receipt":"时间无效"}))
    prompts = []
    class Model:
        model = "fake"
        def complete(self, system, user):
            prompts.append(json.loads(user))
            if len(prompts) == 1:
                return Completion('<schedule>{"tool":{"action":"taskAdd","title":"报告"}}</schedule>')
            return Completion("已完成")
    events = SimpleQueue()
    run_workspace(Model(), "s", {}, events, "owner", "key", "one-shot")
    assert prompts[1]["writeReceipt"]["receipt"] == "时间无效"
    assert "delta" not in events.get()


def test_write_read_write_feedback(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    steps = []
    def post(url, **kwargs):
        step = kwargs["headers"].get("X-Workspace-Step")
        steps.append(step)
        data = {"status":"APPLIED", "receipt":"saved " + step} if step else {"result":"Essay"}
        return httpx.Response(200, request=httpx.Request("POST", url), json=data)
    monkeypatch.setattr(httpx, "post", post)

    class Model:
        model = "fake"
        def complete(self, system, user):
            state = json.loads(user)
            if not steps:
                return Completion('<schedule>{"tool":{"action":"taskAdd","title":"Essay"}}</schedule>')
            if len(steps) == 1:
                assert state["writeReceipt"]["receipt"] == "saved 1"
                return Completion('<schedule>{"tool":{"action":"taskList"}}</schedule>')
            if len(steps) == 2:
                assert state["workspaceObservations"][-1]["result"] == "Essay"
                return Completion('<schedule>{"tool":{"action":"taskEdit","title":"Essay","status":"done"}}</schedule>')
            assert state["writeReceipt"]["receipt"] == "saved 2"
            assert state["remainingWrites"] == 18
            return Completion("两步已核对")
    run_workspace(Model(), "s", {}, SimpleQueue(), "owner", "key", "grant")
    assert steps == ["1", None, "2"]


def test_restart_resumes_with_next_ordinal_and_remaining_budget(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    steps = []
    def post(url, **kwargs):
        steps.append(kwargs["headers"]["X-Workspace-Step"])
        return httpx.Response(200, request=httpx.Request("POST", url),
                              json={"status":"APPLIED", "receipt":"done"})
    monkeypatch.setattr(httpx, "post", post)
    class Model:
        model = "fake"
        def complete(self, system, user):
            state = json.loads(user)
            assert state["remainingWrites"] == 19 - len(steps)
            assert state["previousReceipt"] == "created"
            return Completion("ok" if steps else '<schedule>{"tool":{"action":"taskEdit","title":"Essay","status":"done"}}</schedule>')
    run_workspace(Model(), "s", {"completedOperations":[{"actions":[{"action":"taskAdd","title":"Essay"}]}],
                                  "previousReceipt":"created"}, SimpleQueue(), "owner", "key", "grant")
    assert steps == ["2"]


def test_lost_submit_reply_reconciles_without_replaying(monkeypatch):
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace
    import hashlib
    monkeypatch.setenv("STUDY_DATA_BASE_URL", "http://backend")
    lease = str(uuid4())
    calls, phases, prompts = [], [], []
    def post(url, **kw):
        request = httpx.Request("POST",url)
        if url.endswith("/submit"):
            calls.append(kw["headers"]["X-Tool-Call"])
            assert phases[0]["fingerprint"] == hashlib.sha256(kw["content"]).hexdigest()
            raise httpx.ReadTimeout("lost ACK")
        assert kw["headers"] == {"X-Graph-Lease": lease}
        if url.endswith("/tool-call"):
            phases.append(kw["json"])
            if phases[-1]["phase"] == "reconcile":
                return httpx.Response(200,request=request,json={"state":"SUCCEEDED",
                    "result":{"status":"APPLIED","receipt":"saved once"}})
        return httpx.Response(200,request=request,json={})
    monkeypatch.setattr(httpx,"post",post)
    class Model:
        model = "fake"
        def complete(self,system,user):
            prompts.append(json.loads(user))
            if len(prompts)==1:
                return Completion('<schedule>{"tool":{"action":"taskAdd","title":"Essay"}}</schedule>')
            return Completion("已核对")
    run_workspace(Model(),"s",{},SimpleQueue(),"owner","key","grant",graph_run=lease+"/")
    assert [p["phase"] for p in phases] == ["begin","unknown","reconcile"]
    assert calls == [phases[0]["id"]]
    assert all(p["id"] == calls[0] for p in phases)
    assert prompts[1]["writeReceipt"]["receipt"] == "saved once"
    assert prompts[1]["remainingWrites"] == 19


def test_workspace_streams_final_before_provider_returns():
    from queue import SimpleQueue
    from app.workspace_loop import run_workspace
    events = SimpleQueue()

    class Model:
        model = "test"

        def stream_complete(self, system, user, on_delta):
            parts = ['{"ans', 'wer":"第一段', r'\n第二段"}']
            on_delta(parts[0])
            assert events.empty()
            on_delta(parts[1])
            assert events.get_nowait() == {"delta": "第一段"}
            on_delta(parts[2])
            assert events.get_nowait() == {"delta": "\n第二段"}
            return Completion("".join(parts), 1, 1)

    run_workspace(Model(), "s", {}, events, "owner", None)
    assert "result" in events.get_nowait()
    assert events.empty()

def test_workspace_retry_only_before_public_answer():
    from queue import SimpleQueue
    import pytest
    from app.workspace_loop import run_workspace
    from app.provider import InterruptedStream

    class Model:
        model = "test"
        attempts = 0

        def stream_complete(self, system, user, on_delta):
            self.attempts += 1
            if self.attempts == 1:
                on_delta(first)
                raise InterruptedStream()
            text = '{"answer":"完成"}'
            on_delta(text)
            return Completion(text, 1, 1)

    for first in ('<schedule>', '{"answer":"开始'):
        events = SimpleQueue()
        model = Model()
        if first.startswith('<'):
            run_workspace(model, "s", {}, events, "owner", None)
            assert model.attempts == 2
            assert events.get_nowait() == {"delta": "完成"}
        else:
            with pytest.raises(InterruptedStream):
                run_workspace(model, "s", {}, events, "owner", None)
            assert model.attempts == 1
            assert events.get_nowait() == {"delta": "开始"}
