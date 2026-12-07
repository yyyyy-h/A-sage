import json
from uuid import uuid4

from app.contract import RecentTurn
from app.dialogue import DialogueRequest, Discussion, NodeContext, respond
from app.dialogue_memory import MemoryStoreError, prepare_node_memory
from app.harness import Harness
from app.prompts import NODE_VERSION, _read
from app.provider import Completion
from app.tool_harness import NoteData


class Model:
    model = "test"

    def __init__(self, decisions):
        self.outputs = iter(decisions)
        self.inputs = []

    def complete(self, system, text):
        self.inputs.append((system, json.loads(text)))
        return Completion(next(self.outputs))


def reply(change=None):
    return json.dumps({"answer": "先明确明天从哪里接上，再决定今天是否休息。",
                       "local": {"confusion": "复工时先做什么", "explanationTried": "用了列提纲的例子"},
                       "change": change})


def test_note_destination_must_come_from_the_current_request():
    request = DialogueRequest(text="把讲解记下来，放进自省笔记本",
                              studyNode={"name": "重评", "phase": "explained", "canDraftCurrent": True})
    tool = {"studyAction": "note_current", "evidence": "把讲解记下来"}
    provider = Model([json.dumps({**tool, "notebookName": "其他笔记本"}),
                      json.dumps({**tool, "notebookName": "自省"})])
    result = respond(request, provider)
    assert len(provider.inputs) == 2
    assert result.studyAction == "note_current" and result.notebookName == "自省"


def test_first_lesson_uses_node_model_context_and_note_tools_without_planning():
    note_id = str(uuid4())
    confirmed = {"content": "用计数器举例"}
    recent_status = {"kind": "recent", "content": "这周晚间只有十五分钟", "observedOn": "2026-12-04"}
    lesson = "先想象两个线程同时看到计数器为零。第一个线程写入后，第二个线程需要重新读取。"
    default = Model([])
    selected = Model([
        json.dumps({"searchNotes": {"text": "计数器实验", "count": 2}}),
        json.dumps({"explanation": lesson, "declaredTerms": []}),
        json.dumps({"change": None, "answer": lesson, "declaredTerms": []}),
    ])
    harness = Harness(default, node_provider=selected)

    def search(query):
        assert query.text == "计数器实验"
        return NoteData(materials=[{"source": "实验", "text": "记下每次更新前的值", "noteId": note_id}]), {"status": "ok"}

    result = respond(DialogueRequest(
        text="开始讲解原子更新", studyNode={"phase": "queued", "name": "原子更新"},
        firstLesson={"revisionFeedback": "用白话重写"}, userMemory=[confirmed], recentStatus=[recent_status],
    ), default, harness, note_search=search)

    assert not default.inputs
    assert [call.role for call in harness.invocations] == ["node", "node", "node"]
    assert harness.invocations[-2].status == "invalid"
    assert {call.prompt_version for call in harness.invocations} == {NODE_VERSION}
    system, context = selected.inputs[-1]
    chat = Model([reply()])
    respond(DialogueRequest(text="计数器怎么工作？"), chat)
    assert all(prompt == chat.inputs[0][0] for prompt, _ in selected.inputs)
    assert chat.inputs[0][1]["task"]["action"] == "answer"
    assert context["task"]["action"] == "first_lesson"
    assert context["user_memory"] == [confirmed]
    assert context["recent_status"] == [recent_status]
    assert context["first_lesson"]["revisionFeedback"] == "用白话重写"
    assert context["note_search"]["materials"][0]["noteId"] == note_id
    assert result.answer == lesson and result.declaredTerms == []
    assert result.materialReferences == [{"noteId": note_id, "title": "实验"}]


def test_old_correction_is_compacted_and_recalled_without_sending_raw_history(monkeypatch):
    import app.dialogue_memory as memory
    monkeypatch.setattr(memory, "turn_tokens", lambda turn: 10_000)
    correction = "我卡的是可见性，已经懂了共享同一个变量。"
    source = str(uuid4())
    recent = [{"id": source, "role": "you", "text": correction}, *[
        {"id": str(uuid4()), "role": "agent", "text": f"后续例子 {i}"} for i in range(6)
    ]]
    request = DialogueRequest(text="可见性那步怎么发生？", recent=recent,
                              conversationId=uuid4(), topicId=uuid4(),
                              previous=Discussion(originalQuestion="线程如何共享变量？",
                                                  situation="", tension="", outcome=""))
    entry = {"kind": "correction", "status": "stated", "message_id": source, "quote": "我卡的是可见性",
             "summary": "用户已经理解共享变量，卡在另一个线程什么时候看到修改。"}

    class Store:
        segments = []

        def read_dialogue_memory(self, *key):
            return self.segments.copy()

        def save_dialogue_memory(self, *args):
            segment = args[-1]
            self.segments.append(segment)
            return segment

    store, owner = Store(), uuid4()

    def run(req, outputs):
        provider = Model(outputs)
        harness = Harness(provider)
        respond(req, provider, harness, lambda: prepare_node_memory(store, owner, req, harness))
        return provider, harness

    provider, harness = run(request, [json.dumps({"entries": [entry]}), reply()])
    node = provider.inputs[-1][1]
    assert entry in node["recalled"]
    assert not any(turn["text"] == correction for turn in node["recent"])
    assert [call.role for call in harness.invocations] == ["compression", "node"]
    assert harness.invocations[-1].context["memory"]["recalled_message_ids"] == [source]

    out_of_window = request.model_copy(update={"recent": request.recent[1:]})
    provider, harness = run(out_of_window, [reply()])
    assert provider.inputs[0][1]["recalled"] == [entry]
    assert [call.role for call in harness.invocations] == ["node"]


def test_memory_store_failure_keeps_available_raw_history():
    class Store:
        def read_dialogue_memory(self, *key):
            raise MemoryStoreError()

    request = DialogueRequest(text="刚才那一步？", conversationId=uuid4(), topicId=uuid4(),
                              recent=[{"id": uuid4(), "role": "you", "text": "原话"}])
    provider = Model([])
    recent, recalled, trace = prepare_node_memory(Store(), uuid4(), request, Harness(provider))
    assert recent[0]["text"] == "原话"
    assert recalled == []
    assert trace["status"] == "degraded"


def test_follow_up_that_changes_the_core_problem_stays_with_node():
    previous = Discussion(originalQuestion="怎么把握放纵和放过的界限？",
                          situation="", tension="", outcome="", focus="判断该不该停")
    provider = Model([reply({"kind": "core_confusion", "evidence": "停了回不来", "impact": "讨论恢复行动"})])
    harness = Harness(provider)
    result = respond(DialogueRequest(text="我怕停了回不来", previous=previous,
                      recent=[RecentTurn(role="you", text="某一个节点上的小问题")],
                      nodeContext=NodeContext(confusion="只在节点使用的内容")), provider, harness)
    assert result.action == "reply"
    assert result.discussion.originalQuestion == previous.originalQuestion
    assert result.discussion.focus == "讨论恢复行动"
    assert result.discussion.confusion == "停了回不来"
    assert result.resetNode
    assert [item.role for item in harness.invocations] == ["node"]
    assert provider.inputs[0][1]["local"]["confusion"] == "只在节点使用的内容"


def test_saved_preferences_reach_node_without_dialogue_history():
    provider = Model([reply()])
    harness = Harness(provider)
    respond(DialogueRequest(text="我应该休息吗", learning_preferences={"structure": "先看知识地图"}),
            provider, harness)
    assert provider.inputs[0][1]["learning_preferences"] == {"structure": "先看知识地图"}
    previous_system = _read("node-teaching-v1").rstrip() + "\n\n" + _read("dialogue-node-v20").rstrip()
    assert provider.inputs[0][0].startswith(previous_system + "\n\n## 正式首讲与重讲")
    assert all(call.context["learning_preferences_applied"] for call in harness.invocations)


def test_profile_inference_accepts_only_quotes_from_supplied_dialogues():
    earlier = str(uuid4())
    text = "我会先试用一个月再决定要不要续费"
    quote = "做个小样再投入"
    source = {"id": earlier, "text": quote}
    request = DialogueRequest(text=text, sourceMessageId=uuid4(), profileSources=[source])
    inference = {"kind": "tendency", "basis": "contextual_pattern", "content": "长期投入前倾向先试用", "evidence": text,
                 "inference": {"topic": "投入决策", "supporting": [{"messageId": earlier, "quote": quote}]}}
    provider = Model([json.dumps({**json.loads(reply()), "memorySignal": inference})])
    result = respond(request, provider)
    assert result.memorySignal is not None
    assert result.memorySignal.inference.topic == "投入决策"
    assert provider.inputs[0][1]["profile_sources"] == [source]
    single = {**inference, "inference": {"topic": "投入决策", "supporting": []}}
    provider = Model([json.dumps({**json.loads(reply()), "memorySignal": single})])
    single_request = DialogueRequest(text=text, sourceMessageId=uuid4())
    assert respond(single_request, provider).memorySignal.inference.supporting == []
    assert provider.inputs[0][1]["profile_sources"] == []
    for invalid in (
        {**inference, "basis": "self_statement"},
        {**inference, "explicit": True},
        {**inference, "inference": {"topic": "投入决策", "supporting": [
            {"messageId": earlier, "quote": "未说过的引用"},
        ]}},
    ):
        provider = Model([json.dumps({**json.loads(reply()), "memorySignal": invalid})])
        assert respond(request, provider).memorySignal is None


def test_profile_basis_filters_unqualified_candidates_without_losing_the_answer():
    for text, basis, keep in (
        ("桥是文件夹的名字", None, False),
        ("排练那天我提前离场了", "single_action", False),
        ("队长写道：我看重配合", "third_party", False),
        ("我选搭档时看重配合，因为失误后还能一起调整", "self_statement", True),
    ):
        signal = {"kind": "preference", "content": "选择搭档时看重配合", "evidence": text}
        if basis:
            signal["basis"] = basis
        provider = Model([json.dumps({**json.loads(reply()), "memorySignal": signal})])
        result = respond(DialogueRequest(text=text, sourceMessageId=uuid4()), provider)
        assert result.answer
        assert (result.memorySignal is not None) == keep


def test_local_question_stays_with_node_and_keeps_shared_intent_intact():
    previous = Discussion(originalQuestion="何时该休息？", situation="", tension="原来的权衡",
                          outcome="", focus="继续还是暂停")
    provider = Model([reply()])
    harness = Harness(provider)
    result = respond(DialogueRequest(text="第一步具体怎么做？", previous=previous), provider, harness)
    assert result.discussion == previous
    assert result.nodeContext.confusion == "复工时先做什么"
    assert not result.resetNode
    assert [item.role for item in harness.invocations] == ["node"]


def test_intent_versions_keep_route_progress_separate_from_user_corrections():
    opening_source, correction_source = uuid4(), uuid4()
    original_quote = "我想判断什么时候可以休息"
    provider = Model([reply()])
    opened = respond(DialogueRequest(text="沿着刚才的话继续聊",
                                     recent=[{"id": opening_source, "role": "you", "text": original_quote}]),
                     provider).discussion
    assert opened.intentRevision is None
    assert provider.inputs[0][1]["discussion"]["intentRevision"] is None

    evidence = "我已经试过列提纲了"
    provider = Model([reply({"kind": "progress", "evidence": evidence, "impact": "验证复工时间"})])
    progressed = respond(DialogueRequest(text=evidence, previous=opened), provider).discussion
    assert progressed.focus == "验证复工时间"
    assert progressed.intent == opened.intent
    assert progressed.evidence == opened.evidence
    assert progressed.intentRevision == opened.intentRevision

    evidence = "我担心的是打断节奏，而不是怕休息"
    provider = Model([reply({"kind": "tension", "evidence": evidence, "impact": "改用节奏判断"})])
    revised = respond(DialogueRequest(text=evidence, sourceMessageId=correction_source, previous=progressed),
                      provider).discussion
    assert revised.intent == opened.intent
    assert revised.tension == evidence
    assert revised.evidence == evidence
    assert revised.intentRevision.version == 1
    assert revised.intentRevision.parent_id is None
    assert revised.intentRevision.source_message_id == correction_source


def test_node_cannot_escalate_an_unverifiable_quote():
    previous = Discussion(originalQuestion="何时该休息？", situation="", tension="", outcome="")
    provider = Model([reply({"kind": "intent", "evidence": "完全换了目标", "impact": "重排后续任务"})])
    result = respond(DialogueRequest(text="第一步具体怎么做？", previous=previous), provider)
    assert len(provider.inputs) == 1
    assert result.discussion == previous


def test_question_with_no_study_request_cannot_become_a_curriculum():
    provider = Model([reply()])
    result = respond(DialogueRequest(text="放过和放纵怎么区分？"), provider)
    assert result.action == "reply"
    assert len(provider.inputs) == 1


def test_repair_uses_one_trace_and_keeps_role_metadata():
    provider = Model(["invalid", reply()])
    harness = Harness(provider)
    result = respond(DialogueRequest(text="我应该休息吗"), provider, harness)
    assert result.action == "reply"
    assert [(item.role, item.attempt, item.status) for item in harness.invocations] == [
        ("node", 0, "invalid"), ("node", 1, "ok")]
    assert harness.outcome == "opened"


def test_ordinary_opening_does_not_manufacture_a_shared_dilemma():
    provider = Model([reply()])
    harness = Harness(provider)
    result = respond(DialogueRequest(text="怎么分辨合理调整和逃避？"), provider, harness)
    assert result.action == "reply"
    assert result.discussion.tension == ""
    assert harness.outcome == "opened"
    assert [item.role for item in harness.invocations] == ["node"]


def test_node_can_propose_study_without_a_fixed_phrase():
    text = "我每次看到锁和线程池都卡住，想从基础一路补上来"
    evidence = "想从基础一路补上来"
    provider = Model([
        reply({"kind": "study", "evidence": evidence, "impact": "按顺序补齐 Java 并发前置", "goal": "Java 并发基础"}),
    ])
    harness = Harness(provider)
    result = respond(DialogueRequest(text=text), provider, harness)
    assert result.action == "study"
    assert result.goal == "Java 并发基础"
    assert result.studyIntent.version == 1
    assert result.studyIntent.requestEvidence == evidence
    assert result.studyIntent.originalQuestion == text
    assert [call.role for call in harness.invocations] == ["node"]


def test_study_proposal_requires_a_goal():
    previous = Discussion(originalQuestion="线程和进程怎么区分？", situation="", tension="", outcome="")
    text = "教我为什么线程切换有开销"
    provider = Model([
        reply({"kind": "study", "evidence": text, "impact": "拟议线程基础"}),
    ])
    result = respond(DialogueRequest(text=text, previous=previous), provider)
    assert result.action == "reply"
    assert result.discussion == previous


def test_active_learning_can_request_a_new_path_with_the_previous_goal():
    evidence = "我想按读懂异步框架重排路线"
    provider = Model([reply({"kind": "study", "evidence": evidence,
                             "impact": "以读懂异步框架源码为目标", "goal": "异步框架原理"})])
    request = DialogueRequest(text=evidence, studyNode={
        "name": "线程", "phase": "explained",
        "task": {"goal": "并发编程", "why": "", "focus": "", "nextUse": ""},
    })
    result = respond(request, provider)
    assert result.action == "study"
    assert result.goal == "异步框架原理"
    assert result.studyIntent.previousGoal == "并发编程"
    assert len(provider.inputs) == 1


def test_discussion_closes_only_after_user_explicitly_says_it_is_resolved():
    previous = Discussion(originalQuestion="怎么判断？", situation="", tension="", outcome="")
    provider = Model([])
    result = respond(DialogueRequest(text="这个问题想清楚了。", previous=previous), provider)
    assert result.discussion.resolved
    assert provider.inputs == []

def test_node_receives_long_history_by_token_budget(monkeypatch):
    from app import context_budget

    monkeypatch.setattr(context_budget, "_count", len)
    recent = [{"role": "you", "text": f"{i:04d} " + "a" * 9_000} for i in range(37)]
    request = DialogueRequest(text="我应该休息吗", recent=recent)
    provider = Model([reply()])
    harness = Harness(provider)
    respond(request, provider, harness)

    for (_, context), invocation in zip(provider.inputs, harness.invocations, strict=True):
        history = context["recent"]
        assert history[-1]["text"] == recent[-1]["text"]
        assert len(history) > 24
        assert len(history) < len(recent)
        usage = invocation.context
        remaining = usage["budget"] - usage["system_tokens"] - usage["context_tokens"] - usage["history_tokens"]
        # Keep as many complete turns as fit after the current prompt and framing allowance.
        next_turn = recent[-len(history) - 1]
        assert 64 <= remaining < 64 + context_budget.turn_tokens(next_turn)
        assert invocation.context["history_truncated"]


def test_parallel_observations_and_scoped_correction():
    previous = uuid4()
    current = "其实是在等新版材料，我今天能集中精神。需要上线才看回滚方案。"
    req = DialogueRequest(text=current, recentStatus=[{"memoryId": str(previous), "preliminary": True, "kind": "recent"}])
    status = {"kind": "recent", "basis": "self_statement", "content": "今天能集中精神",
              "evidence": "我今天能集中精神", "revises": str(previous)}
    tendency = {"kind": "tendency", "basis": "contextual_pattern", "content": "上线时关注回滚方案",
                "evidence": "需要上线才看回滚方案", "inference": {"topic": "上线选择"}}
    signals = [status, tendency, {**status, "evidence": "不存在的引文"}, {**status, "revises": str(uuid4())}]
    req.sourceMessageId = uuid4()
    model = Model([json.dumps({**json.loads(reply()), "memorySignals": signals})])
    observations = respond(req, model).memorySignals
    assert [s.kind for s in observations] == ["recent", "tendency"]
    assert observations[0].revises == previous


def test_profile_recall_considers_older_entries_and_allows_no_match():
    from app.profile_recall import select_profile
    pool = [{"kind": "interest", "content": f"兴趣{i}"} for i in range(48)]
    relevant = {"kind": "tendency", "content": "重要变更前会保留恢复原状的办法", "preliminary": True}
    req = DialogueRequest(text="上线前该准备什么？", profilePool=[*pool, relevant])
    model = Model(['{"matches":[]}', '{"matches":[{"index":0,"score":3}]}'])
    result = select_profile(req, Harness(model))
    assert result.userMemory == [relevant]
    model = Model(['{"matches":[]}', '{"matches":[]}'])
    assert select_profile(req, Harness(model)).userMemory == []
