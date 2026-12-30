"""Executable boundaries for both production adapters. No provider credentials needed."""
import ast
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from queue import SimpleQueue

import pytest

from app import agent_loop, dialogue, workspace_loop
from app.provider import Completion

ADAPTERS = (dialogue, workspace_loop)


def test_only_shared_runtime_owns_graph_and_dispatch():
    root = Path(agent_loop.__file__).parent
    for path in root.rglob("*.py"):
        if path == Path(agent_loop.__file__):
            continue
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8-sig"))):
            if isinstance(node, ast.ImportFrom):
                assert (node.module or "").split(".")[0] != "langgraph", path
            if isinstance(node, ast.Import):
                assert all(n.name.split(".")[0] != "langgraph" for n in node.names), path
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
                assert node.name != "run_loop", path
    for adapter in ADAPTERS:
        assert adapter.run_loop is agent_loop.run_loop
        tree = ast.parse(Path(adapter.__file__).read_text(encoding="utf-8-sig"))
        calls = [n for n in ast.walk(tree) if isinstance(n, ast.Call)]
        assert sum(isinstance(n.func, ast.Name) and n.func.id == "run_loop" for n in calls) == 1
        assert not any(isinstance(n.func, ast.Attribute) and n.func.attr == "execute" for n in calls)


def test_production_entries_invoke_the_same_compiled_graph(monkeypatch):
    from langgraph.graph.state import CompiledStateGraph
    graph = agent_loop.GRAPH
    assert isinstance(graph, CompiledStateGraph)
    visits = []
    original = graph.invoke

    def invoke(*args, **kwargs):
        visits.append(graph)
        return original(*args, **kwargs)

    monkeypatch.setattr(graph, "invoke", invoke)

    class Model:
        model = "fake"
        def __init__(self, text):
            self.text = text
        def complete(self, system, user):
            return Completion(self.text, 1, 1)

    reply = dialogue.respond(dialogue.DialogueRequest(text="你好", general=True),
                             Model('{"answer":"你好","local":{}}'))
    assert reply.answer == "你好" and visits == [graph]
    events = SimpleQueue()
    workspace_loop.run_workspace(Model("你好"), "test", {}, events, "owner", None)
    assert events.get_nowait()["delta"] == "你好"
    assert visits == [graph, graph]


@pytest.mark.parametrize("adapter", ADAPTERS)
def test_common_limits_and_observations(adapter):
    calls = []
    read = agent_loop.Read("one", lambda: calls.append("observed"))
    assert adapter.run_loop(lambda n: read, str, max_reads=2) == "duplicate"
    assert calls == ["observed"]
    assert adapter.run_loop(lambda n: read, str, max_reads=0) == "limit"
    assert adapter.run_loop(lambda n: read, str, max_reads=2, seconds=0) == "timeout"
    assert calls == ["observed"]
    with pytest.raises(RuntimeError, match="failed"):
        adapter.run_loop(lambda n: agent_loop.Read("bad", lambda: fail()), str, max_reads=1)


def fail():
    raise RuntimeError("failed")


def test_concurrent_runs_isolate_tool_keys_and_retry_budgets(monkeypatch):
    monkeypatch.setattr(agent_loop, "sleep", lambda _: None)
    def invoke(index):
        seen = []
        def decide(remaining):
            if remaining:
                assert all(agent_loop.reserve_retry() for _ in range(3))
                return agent_loop.Read("same", lambda: seen.append(index))
            assert not agent_loop.reserve_retry()
            return agent_loop.Finish(seen)
        return ADAPTERS[index % 2].run_loop(decide, str, max_reads=1)
    with ThreadPoolExecutor(max_workers=4) as pool:
        assert list(pool.map(invoke, range(12))) == [[i] for i in range(12)]


def test_write_capability_and_full_budget():
    calls = []
    submit = agent_loop.Submit("write", lambda: calls.append("write"))
    assert agent_loop.run_loop(lambda n: submit, str) == "limit"
    assert not calls

    def decide(remaining):
        if len(calls) == 16:
            return agent_loop.Finish("done")
        if len(calls) % 2:
            return agent_loop.Submit(str(remaining), lambda: calls.append("write"))
        return agent_loop.Read("check", lambda: calls.append("read"))

    assert agent_loop.run_loop(decide, str, max_writes=8) == "done"
    assert calls == ["read", "write"] * 8


def test_submit_with_unknown_result_is_not_replayed():
    calls = []
    def submit():
        calls.append(1)
        raise TimeoutError()
    assert agent_loop.run_loop(lambda n: agent_loop.Submit("a", submit), str, max_writes=8) == "timeout"
    assert calls == [1]


@pytest.mark.parametrize("adapter", ADAPTERS)
def test_checkpoint_interrupt_resume_and_process_recovery(adapter, monkeypatch):
    import json
    from uuid import uuid4
    monkeypatch.setattr(agent_loop, "_event", lambda *args, **kw: {})
    checkpoints = []
    calls = []
    lease = str(uuid4())
    monkeypatch.setattr(agent_loop, "sleep", lambda _: None)
    monkeypatch.setattr(agent_loop, "_persist", lambda key, state: checkpoints.append((key, state)))

    def decide(left):
        if not calls:
            assert all(agent_loop.reserve_retry() for _ in range(3))
            return agent_loop.Read("private query", lambda: calls.append(left))
        assert checkpoints
        return agent_loop.Finish(left)

    assert adapter.run_loop(decide, str, graph_run=lease + "/") == 39
    assert calls == [40]
    assert len(checkpoints) == 1 and checkpoints[0][0] == lease
    assert checkpoints[0][1] == dict(reads=39,writes=0,retry=False,retries=0,calls=49,
                                      rounds=50,stalls=0,until=checkpoints[0][1]["until"])
    assert not agent_loop._SAVER.storage

    def resumed(left):
        assert left == 39
        assert not agent_loop.reserve_retry()
        return agent_loop.Submit("forbidden", lambda: calls.append(left))

    restored = str(uuid4()) + "/" + json.dumps(checkpoints[0][1])
    assert adapter.run_loop(resumed, str, graph_run=restored, max_writes=8) == "limit"
    assert calls == [40]
    assert not agent_loop._SAVER.storage


def test_lost_checkpoint_ack_does_not_resubmit(monkeypatch):
    from uuid import uuid4
    monkeypatch.setattr(agent_loop, "_event", lambda *args, **kw: {})
    executed = []
    def reject(key, snapshot):
        assert snapshot["writes"] == 7
        raise RuntimeError("stale")
    monkeypatch.setattr(agent_loop, "_persist", reject)
    with pytest.raises(RuntimeError, match="stale"):
        agent_loop.run_loop(lambda _: agent_loop.Submit("command", lambda: executed.append(1)),
                            str, max_writes=8, graph_run=str(uuid4()) + "/")
    assert executed == [1]
    assert not agent_loop._SAVER.storage


@pytest.mark.parametrize("adapter", ADAPTERS)
def test_combined_cap_and_stalled_reads(adapter):
    calls = []
    def action(left):
        i = len(calls)
        kind = agent_loop.Submit if i % 3 == 0 else agent_loop.Read
        return kind(str(i),lambda: calls.append(i))
    assert adapter.run_loop(action,str,max_writes=20) == "limit"
    assert len(calls) == 50
    calls.clear()
    def empty(left):
        return agent_loop.Read(str(left), lambda: calls.append(left) or "empty")
    assert adapter.run_loop(empty,str) == "stalled"
    assert len(calls) == 3


def test_model_round_cap_covers_repair_calls():
    calls = []
    def decide(_):
        for i in range(51):
            agent_loop.model_start()
            calls.append(i)
    assert agent_loop.run_loop(decide,str) == "limit"
    assert len(calls) == 50


@pytest.mark.parametrize("adapter", ADAPTERS)
def test_resume_near_limit_exposes_real_budget_without_replaying(adapter,monkeypatch):
    import json
    from uuid import uuid4
    seen = []
    monkeypatch.setattr(agent_loop,"trace",lambda stage,*args: seen.append(stage))
    checkpoint = dict(reads=20, writes=2, calls=1, rounds=3, retry=False, retries=0, stalls=2)
    def decide(n):
        context = {"remainingWrites": 20}
        agent_loop.advise(context)
        assert context["remainingWrites"] == n == 1
        assert context["executionBudget"]["toolsLeft"] == 1
        assert "总结剩余步骤" in context["executionBudget"]["guidance"]
        return agent_loop.Finish("summary")
    assert adapter.run_loop(decide,str,max_writes=20,graph_run=str(uuid4()) + "/" + json.dumps(checkpoint)) == "summary"
    assert seen == ["recover","finish"]
