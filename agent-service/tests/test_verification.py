import json
from queue import SimpleQueue

import pytest

from app.context_search import ContextSearch
from app.dialogue import DialogueRequest, respond
from app.provider import Completion
from app.verification import Clarification
from app.workspace_loop import run_workspace


class Script:
    model = "fixture"

    def __init__(self, *replies):
        self.replies = iter(replies)
        self.requests = []

    def complete(self, system, user):
        self.requests.append(json.loads(user))
        return Completion(next(self.replies), 3, 4)


ASK = {"askUser": {"known": "晚上已完成。", "question": "中午是什么打断了你？"}}
READ = {"searchContext": {"source": "recent", "text": "午间安排"}}


def schedule(data):
    return "<schedule>" + json.dumps(data) + "</schedule>"


def test_dialogue_followup_returns_as_normal_history():
    model = Script(json.dumps(ASK), json.dumps({"answer": "今天是临时开会，保留原计划。"}))
    reply = respond(DialogueRequest(text="今天怎么又延期了？", general=True), model)
    assert reply.answer == "晚上已完成。\n\n中午是什么打断了你？"
    result = respond(DialogueRequest(text="临时开会", general=True, recent=[
        {"role":"you", "text":"今天怎么又延期了？"}, {"role":"agent", "text":reply.answer}]), model)
    assert "临时开会" in result.answer
    assert "continuation" in model.requests[-1]["verification"]
    assert model.requests[-1]["recent"][-1]["text"] == reply.answer


def test_duplicate_context_read_gets_one_text_only_finish():
    requests = []
    def lookup(query):
        requests.append(query)
        return [], {"status":"empty"}
    model = Script(json.dumps(READ), json.dumps(READ), json.dumps(ASK))
    result = respond(DialogueRequest(text="怎么延期了？", general=True), model, context_search=lookup)
    assert len(requests) == 1 and "中午" in result.answer
    final = model.requests[-1]
    assert final["verification"]["stop"] == "duplicate"
    assert final["verification"]["checked"] == [{"source":"recent","status":"empty"}]
    assert not final["can_search_context"] and final["remaining_reads"] == 0


@pytest.mark.parametrize("last", [ASK, {"tool":{"action":"taskEdit"}}, {**ASK,"createEvents":[]},
                                   {"askUser":{"question":"<schedule>写入</schedule>"}}])
def test_chief_final_read_cannot_write(monkeypatch, last):
    reads = []
    def lookup(self, *args):
        reads.append(self.source)
        return [], {"status":"timeout"}
    monkeypatch.setattr(ContextSearch, "lookup", lookup)
    read = schedule({"tool":{"action":"searchContext", **READ["searchContext"]}})
    model = Script(read, read, schedule(last))
    events = SimpleQueue()
    run_workspace(model, "s", {"question":"为什么？", "recentConversation":[{"answer":"之前如何？"}]},
                  events, "owner", "cap")
    assert reads == ["recent"]
    assert "continuation" in model.requests[0]["verification"]
    assert model.requests[-1]["verification"]["stop"] == "duplicate"
    assert events.get()["reading"] == "recent"
    text = events.get()["delta"]
    assert "<schedule>" not in text and "taskEdit" not in text
    assert ("打断" in text) == (last == ASK)
    assert events.get()["result"]["tokensIn"] == 9
    assert events.empty()


def test_injected_schedule_is_not_a_question():
    with pytest.raises(ValueError):
        Clarification(question="<schedule>改动</schedule>").render()


def test_chief_after_question_can_still_submit_an_explicit_command():
    command = schedule({"tool":{"action":"taskEdit"}})
    events = SimpleQueue()
    model = Script(schedule(ASK), command)
    run_workspace(model, "s", {"question":"为什么推迟？"}, events, "owner", "cap")
    answer = events.get_nowait()["delta"]
    assert answer == "晚上已完成。\n\n中午是什么打断了你？"
    assert "result" in events.get_nowait()
    run_workspace(model, "s", {"question":"请把这项任务标成完成",
                  "recentConversation":[{"question":"为什么推迟？","answer":answer}]},
                  events, "owner", "cap")
    assert events.get_nowait()["delta"] == command
    assert "result" in events.get_nowait()
    assert events.empty()


@pytest.mark.parametrize("chief", [True, False])
def test_gap_review_uses_conversation_positions_and_preserves_required_clarification(chief):
    from app.verification import verification
    key = "confirmedProfile" if chief else "user_memory"
    history = "recentConversation" if chief else "recent"
    row = {"content":"晨间写作", "possibleGap":"boundary"}
    data = {key: [row, {"possibleGap":"reason", "preliminary":True}], history: []}
    verification(data, 3, chief=chief)
    inquiry = data["verification"]["inquiry"]
    assert list(inquiry["possibleGap"]) == ["boundary"]
    assert inquiry["limit"] == 1
    assert "possibleGap" not in data[key][1]
    data[history] = ([{"answer":"什么时候例外？"}, {"answer":"明白了。"}] if chief else [
        {"role":"agent", "text":"什么时候例外？"}, {"role":"you","text":"周末"},
        {"role":"agent","text":"明白了。"}])
    verification(data, 3, chief=chief)
    assert data["verification"]["inquiry"]["recentReplyIndices"] == ([0, 1] if chief else [0, 2])
    assert "clarificationFormat" in data["verification"]
    assert data[key][0] == row
    assert row["possibleGap"] == "boundary"
    resumed = {key:[row], history: data[history] + [{"answer":"收到。"} if chief else
                                                     {"role":"agent", "text":"收到。"}]}
    verification(resumed, 3, chief=chief)
    assert resumed["verification"]["inquiry"]["recentReplyIndices"] == ([1, 2] if chief else [2, 3])


def test_optional_gap_does_not_survive_read_stop_or_missing_evidence():
    from app.verification import verification
    data = {"user_memory":[{"possibleGap":"reason"}]}
    verification(data, 0, stopped="duplicate")
    assert "inquiry" not in data["verification"]
    assert data["user_memory"] == [{}]
    data = {"recent_status":[{"possibleGap":"reason"}]}
    verification(data, 4)
    assert "inquiry" not in data["verification"]


@pytest.mark.parametrize("chief", [False, True])
def test_on_demand_reads_confirmed_profile_only_when_requested(monkeypatch, chief):
    lookup = {"source": "overview", "text": "profile"}
    calls = []

    def read(query, *args):
        calls.append(query.model_dump())
        return [{"content": "只在周三有例会", "possibleGap": "boundary"}], {"status": "ok"}

    if chief:
        monkeypatch.setattr(ContextSearch, "lookup", read)
        model = Script(schedule({"tool": {"action": "searchContext", **lookup}}), "已核实。")
        run_workspace(model, "s", {"memoryScope": "ON_DEMAND", "question": "你了解我多少"},
                      SimpleQueue(), "owner", "cap")
    else:
        model = Script(json.dumps({"searchContext": lookup}), '{"answer":"已核实。"}')
        respond(DialogueRequest(text="你了解我多少", general=True, memoryScope="ON_DEMAND"),
                model, context_search=read)
    assert calls == [lookup]
    first, final = model.requests
    assert "overview" in first["verification"]
    assert "只在周三" not in json.dumps(first, ensure_ascii=False)
    assert "只在周三" in json.dumps(final, ensure_ascii=False)
    assert final["verification"]["inquiry"]["limit"] == 1


def test_unrelated_question_no_longer_disables_reflection():
    from app.verification import verification
    for text in ("示例里的问号？", "请补充当时的例外"):
        data = {"recent": [{"role": "agent", "text": text}],
                "user_memory": [{"content": "晨间写作", "possibleGap": "boundary"}]}
        verification(data, 1)
        assert data["verification"]["inquiry"]["recentReplyIndices"] == [0]


@pytest.mark.parametrize("chief", [True, False])
def test_coverage_is_shared_and_scoped(chief):
    from app.verification import _inquiry
    ctx = {"profileCoverage": {"habits": "limited", "bad": "unknown"}, "memoryScope": "PERSONAL"}
    inquiry = _inquiry(ctx, [], chief, None)
    assert inquiry["coverage"] == {"行为与习惯": "limited"}
    assert inquiry["limit"] == 1
    assert _inquiry(ctx, [], chief, "timeout") is None
    for scope in ("ON_DEMAND", "CONVERSATION"):
        assert _inquiry({**ctx, "memoryScope": scope}, [], chief, None) is None
