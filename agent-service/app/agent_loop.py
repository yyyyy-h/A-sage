"""Shared LangGraph runtime for interactive agents. Java owns durable business receipts."""
import hashlib
import json
import os
from uuid import uuid4, UUID

import httpx
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.types import Command, interrupt
from contextvars import ContextVar
from dataclasses import dataclass
from time import monotonic, sleep, time
from pathlib import Path
from typing import Any, Callable, Generic, Literal, TypeVar

from langgraph.graph import END, START, StateGraph
from langgraph.runtime import Runtime
from typing_extensions import TypedDict

T = TypeVar("T")
_deadline: ContextVar[float | None] = ContextVar("agent_deadline", default=None)


LIMITS = json.loads((Path(__file__).resolve().parents[2] / "contracts" / "agent-budget.json").read_text())
DEFAULT_READS = LIMITS["reads"]
DEFAULT_WRITES = LIMITS["writes"]


@dataclass
class Budget:
    lease: str
    reads: int
    writes: int
    until: int
    rounds: int = LIMITS["rounds"]
    calls: int = LIMITS["calls"]
    retries: int = LIMITS["retries"]
    stalls: int = 0

    def snapshot(self):
        return dict(reads=self.reads, writes=self.writes, rounds=self.rounds, calls=self.calls,
                    retries=self.retries, retry=self.retries > 0, stalls=self.stalls, until=self.until)


_budget: ContextVar[Budget | None] = ContextVar("agent_budget", default=None)


def trace(stage: str, label: str = "", elapsed: int = 0):
    budget = _budget.get()
    if not budget or not budget.lease:
        return
    try:
        url = os.environ["STUDY_DATA_BASE_URL"].rstrip("/") + "/internal/workspace/trace"
        response = httpx.post(url, headers={"X-Graph-Lease": budget.lease},
                              json=dict(stage=stage, label=label, elapsedMs=elapsed, budget=budget.snapshot()),
                              timeout=min(2, max(.1, budget.until / 1000 - time())))
        response.raise_for_status()
    except (httpx.HTTPError, KeyError):
        # Observability failure must never cause a tool to be replayed.
        return


def advise(context: dict):
    budget = _budget.get()
    if budget:
        seconds = max(0, int(budget.until / 1000 - time()))
        reads = min(budget.reads, budget.calls)
        writes = min(budget.writes, budget.calls, context.get("remainingWrites", budget.writes))
        if "remainingWrites" in context:
            context["remainingWrites"] = writes
        closing = min(budget.calls, budget.rounds, reads + writes) <= 3 or seconds < 30 or budget.stalls >= LIMITS["stalls"] - 1
        context["executionBudget"] = dict(roundsLeft=budget.rounds, toolsLeft=budget.calls,
            readsLeft=reads, writesLeft=writes, secondsLeft=seconds,
            guidance="优先核对已完成事项并总结剩余步骤，避免启动新任务。" if closing
            else "根据进展选择必要操作，完成后立即回答。")


def pause_summary(reason: str) -> str:
    budget = _budget.get()
    cause = {"stalled": "连续多次操作没有新进展。", "limit": "本轮执行额度已用完。",
             "timeout": "本轮执行已超时。"}[reason]
    counts = f"本轮已发起 {LIMITS['rounds'] - budget.rounds} 次决策、{LIMITS['calls'] - budget.calls} 次工具调用。"
    return cause + counts + "可以补充信息后继续，已执行的更改请以回执为准。"


class BudgetExhausted(Exception):
    pass


def model_start():
    budget = _budget.get()
    if budget:
        if not budget.rounds:
            raise BudgetExhausted()
        budget.rounds -= 1
        trace("decide")


def reserve_retry() -> bool:
    budget = _budget.get()
    if not budget or not budget.retries or io_timeout(5) < 2:
        return False
    budget.retries -= 1
    trace("retry")
    sleep(.25)
    return True


def io_timeout(limit: float) -> float:
    deadline = _deadline.get()
    if deadline is None:
        return limit
    remaining = deadline - monotonic()
    if remaining <= 0:
        raise TimeoutError("Agent turn expired")
    return min(limit, remaining)


@dataclass(frozen=True)
class Read:
    key: str
    execute: Callable[[], Any]
    label: str = "read"


@dataclass(frozen=True)
class Submit:
    key: str
    execute: Callable[[], None]
    command: str | None = None
    observe_receipt: Callable[[dict], None] | None = None
    label: str = "submit"


@dataclass(frozen=True)
class Finish(Generic[T]):
    value: T




class _State(TypedDict):
    reads_left: int
    writes_left: int
    route: Literal["read", "submit", "finish", "stop"]
    reason: str


@dataclass
class _Invocation:
    # Keep closures, tool arguments and model replies out of graph state and traces.
    decide: Callable[[int], Read | Submit | Finish[Any]]
    stop: Callable[[str], Any]
    deadline: float
    seen: set[str]
    submitted: set[str]
    lease: str = ""
    action: Read | Submit | None = None
    result: Any = None


def _decide(state: _State, runtime: Runtime[_Invocation]) -> dict:
    run = runtime.context
    if monotonic() >= run.deadline:
        return {"route": "stop", "reason": "timeout"}
    budget = _budget.get()
    if budget.stalls >= LIMITS["stalls"]:
        return {"route": "stop", "reason": "stalled"}
    if not budget.calls or not budget.rounds:
        return {"route": "stop", "reason": "limit"}
    decision = run.decide(min(state["reads_left"],budget.calls))
    if monotonic() >= run.deadline:
        return {"route": "stop", "reason": "timeout"}
    if isinstance(decision, Finish):
        trace("finish")
        run.result = decision.value
        return {"route": "finish"}
    if not isinstance(decision, (Read, Submit)):
        raise TypeError("Unsupported agent decision")
    write = isinstance(decision, Submit)
    if state["writes_left" if write else "reads_left"] <= 0:
        return {"route": "stop", "reason": "limit"}
    if decision.key in (run.submitted if write else run.seen):
        return {"route": "stop", "reason": "duplicate"}
    run.action = decision
    return {"route": "submit" if write else "read"}


_call_id: ContextVar[str | None] = ContextVar("tool_call_id", default=None)


def tool_headers() -> dict[str, str]:
    current = _call_id.get()
    return {"X-Tool-Call": current} if current else {}


def _event(lease: str, call_id: str, phase: str, **fields) -> dict:
    url = os.environ["STUDY_DATA_BASE_URL"].rstrip("/") + "/internal/workspace/tool-call"
    response = httpx.post(url, headers={"X-Graph-Lease": lease}, timeout=io_timeout(5),
                          json={"id": call_id, "phase": phase, **fields})
    response.raise_for_status()
    return response.json()


def _dispatch(lease: str, action: Read | Submit):
    if not lease:
        return action.execute()
    write = isinstance(action, Submit)
    call_id = str(uuid4())
    identity = action.command if write and action.command is not None else action.key
    _event(lease, call_id, "begin", operation="submit" if write else "read",
           fingerprint=hashlib.sha256(identity.encode()).hexdigest())
    token = _call_id.set(call_id)
    try:
        outcome = action.execute()
    except Exception:
        if not write:
            _event(lease, call_id, "failed")
            raise
        # The mutation may have committed. Only query its original receipt.
        trace("unknown")
        _event(lease, call_id, "unknown")
        result = _event(lease, call_id, "reconcile").get("result")
        if not isinstance(result, dict) or action.observe_receipt is None:
            raise
        trace("reconciled")
        return action.observe_receipt(result)
    else:
        if not write:
            _event(lease, call_id, "done")
        return outcome
    finally:
        _call_id.reset(token)


def _execute(state: _State, runtime: Runtime[_Invocation]) -> dict:
    run = runtime.context
    action, run.action = run.action, None
    if action is None:
        raise RuntimeError("Missing tool decision")
    if monotonic() >= run.deadline:
        raise TimeoutError("Tool deadline expired")
    # No graph retry policy on tool nodes. An interrupted submit may have committed.
    budget = _budget.get()
    started = monotonic()
    write = isinstance(action, Submit)
    budget.calls -= 1
    if write:
        budget.writes -= 1
    else:
        budget.reads -= 1
    trace("submit" if write else "read", action.label)
    try:
        outcome = _dispatch(run.lease, action)
    except Exception:
        trace("failed", action.label, int((monotonic()-started)*1000))
        raise
    stalled = outcome is False or outcome in ("empty", "error", "unavailable", "timeout", "invalid",
                                              "REJECTED", "FAILED", "PARTIAL", "ROLLED_BACK", "DUPLICATE")
    budget.stalls = budget.stalls + 1 if stalled else 0
    summary = outcome if write and outcome in ("APPLIED","UNDONE","REJECTED","PARTIAL","ROLLED_BACK",
                                              "DUPLICATE","CONFIRM","QUESTION","UNCHANGED") else action.label
    trace(("empty" if outcome == "empty" else "failed") if stalled else "done",
          summary, int((monotonic()-started)*1000))
    if isinstance(action, Submit):
        run.submitted.add(action.key)
        run.seen.clear()
        return {"writes_left": state["writes_left"] - 1}
    run.seen.add(action.key)
    return {"reads_left": state["reads_left"] - 1}


def _stop(state: _State, runtime: Runtime[_Invocation]) -> dict:
    run = runtime.context
    trace(state["reason"])
    run.result = run.stop(state["reason"])
    if state["reason"] != "timeout" and monotonic() >= run.deadline:
        run.result = run.stop("timeout")
    return {}


def _boundary(state: _State, runtime: Runtime[_Invocation]) -> dict:
    # This node can be re-entered on resume. Never dispatch a tool here.
    if runtime.context.lease:
        snapshot = _budget.get().snapshot()
        if interrupt(snapshot) is not True:
            raise RuntimeError("Checkpoint acknowledgement missing")
    return {}


def _persist(lease: str, snapshot: dict) -> None:
    url = os.environ["STUDY_DATA_BASE_URL"].rstrip("/") + "/internal/workspace/checkpoint"
    response = httpx.post(url, headers={"X-Graph-Lease": lease}, json=snapshot, timeout=io_timeout(5))
    response.raise_for_status()


_SAVER = InMemorySaver()


def _compile():
    graph = StateGraph(_State, context_schema=_Invocation)
    graph.add_node("decide", _decide)
    graph.add_node("read", _execute)
    graph.add_node("submit", _execute)
    graph.add_node("stop", _stop)
    graph.add_edge(START, "decide")
    graph.add_conditional_edges("decide", lambda state: state["route"],
                                {"read": "read", "submit": "submit", "stop": "stop", "finish": END})
    graph.add_node("boundary", _boundary)
    graph.add_edge("read", "boundary")
    graph.add_edge("submit", "boundary")
    graph.add_edge("boundary", "decide")
    graph.add_edge("stop", END)
    return graph.compile(checkpointer=_SAVER, name="a-sage-harness")


GRAPH = _compile()


def run_loop(decide: Callable[[int], Read | Submit | Finish[T]], stop: Callable[[str], T],
             *, max_reads: int = DEFAULT_READS, max_writes: int = 0, seconds: float = LIMITS["seconds"],
             graph_run: str | None = None) -> T:
    """Run a fresh invocation on the shared graph. Write access requires explicit opt-in."""
    if not 0 <= max_reads <= DEFAULT_READS or not 0 <= max_writes <= DEFAULT_WRITES:
        raise ValueError("Invalid tool budget")
    lease, _, encoded = (graph_run or "").partition("/")
    thread = str(uuid4())
    config = {"configurable": {"thread_id": thread},
              "recursion_limit": 3 * (max_reads + max_writes) + 6}
    state = {"reads_left": max_reads, "writes_left": max_writes, "route": "finish", "reason": ""}
    budget = Budget(lease,max_reads,max_writes,int((time()+seconds)*1000))
    if lease:
        lease = str(UUID(lease))
    if encoded:
        # Project only budget channels into a new thread. Fresh policy and receipts
        # can reduce the allowance. An old checkpoint can never grant a tool.
        saved = json.loads(encoded)
        for channel in ("reads", "writes"):
            if type(saved[channel]) is not int or not 0 <= saved[channel] <= LIMITS[channel]:
                raise ValueError("Invalid checkpoint budget")
            state[channel + "_left"] = min(state[channel + "_left"], saved[channel])
        budget.reads, budget.writes = state["reads_left"], state["writes_left"]
        for name in ("calls", "rounds", "retries", "stalls"):
            value = saved.get(name, getattr(budget,name))
            if type(value) is not int or not 0 <= value <= LIMITS[name]:
                raise ValueError("Invalid checkpoint budget")
            setattr(budget,name,value)
        if not saved["retry"]:
            budget.retries = 0
        if saved.get("until"):
            budget.until = min(budget.until,saved["until"])
            seconds = min(seconds,budget.until / 1000 - time())
    run = _Invocation(decide, stop, monotonic() + seconds, set(), set(), lease)
    token = _deadline.set(run.deadline)
    local = _budget.set(budget)
    try:
        if encoded:
            trace("recover")
            GRAPH.update_state(config, state, as_node="boundary")
        output = GRAPH.invoke(None if encoded else state, config=config, context=run, durability="sync")
        while pauses := output.get("__interrupt__"):
            pause, = pauses
            _persist(lease, pause.value)
            output = GRAPH.invoke(Command(resume={pause.id: True}), config=config,
                                  context=run, durability="sync")
        return run.result
    except BudgetExhausted:
        trace("limit")
        return stop("limit")
    except TimeoutError:
        trace("timeout")
        return stop("timeout")
    except Exception:
        trace("failed")
        raise
    finally:
        _budget.reset(local)
        _deadline.reset(token)
        _SAVER.delete_thread(thread)
