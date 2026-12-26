"""服务逻辑测试：用可编排的假模型，不花钱、不联网。"""

from __future__ import annotations

import json
import uuid
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app import service
from app.contract import AgentRequest
from app.main import app, get_provider
from app.provider import Completion, LlmUnavailable

FIXTURES = Path(__file__).resolve().parents[2] / "contracts" / "fixtures"


class FakeProvider:
    model = "fake-model"

    def __init__(self, replies: list[str]) -> None:
        self.replies = list(replies)
        self.calls = 0

    def complete(self, system: str, user: str) -> Completion:
        self.calls += 1
        if not self.replies:
            raise LlmUnavailable("假模型：没有更多回复")
        return Completion(text=self.replies.pop(0), tokens_in=10, tokens_out=5)


def _request(name: str = "teach.request.json") -> AgentRequest:
    return AgentRequest.model_validate(json.loads((FIXTURES / name).read_text(encoding="utf-8")))


GOOD_PROPOSAL = json.dumps(
    {
        "explanation": "幂等就是同一请求重复执行对状态影响相同，用来兜住重试带来的重复请求。",
        "new_terms": [],
    },
    ensure_ascii=False,
)

GOOD_JUDGEMENT = json.dumps(
    {
        "passed": False,
        "mandatory_missing": ["M2"],
        "bonus_missing": ["B1"],
        "feedback": "没说清什么时候不成立。",
    },
    ensure_ascii=False,
)


def test_proposal_ok() -> None:
    resp = service.run(_request(), FakeProvider([GOOD_PROPOSAL]))
    assert resp.status == "ok"
    assert resp.payload is not None
    assert resp.trace is not None
    assert resp.trace.repair_attempts == 0
    assert resp.trace.prompt_version.startswith("proposer-system")


def test_repair_loop_recovers() -> None:
    """第一次输出不是 JSON → 修复循环 → 第二次合法。"""
    provider = FakeProvider(["我觉得讲得挺好的", GOOD_PROPOSAL])
    resp = service.run(_request(), provider)
    assert resp.status == "ok"
    assert provider.calls == 2
    assert resp.trace is not None
    assert resp.trace.repair_attempts == 1


def test_reject_after_retries() -> None:
    provider = FakeProvider(["乱码"] * 3)
    resp = service.run(_request(), provider)
    assert resp.status == "rejected"
    assert resp.error is not None
    assert resp.error.code == "OUTPUT_INVALID"


def test_rejects_extra_fields_from_model() -> None:
    """模型夹带字段 → 契约拒绝 → 修复后仍带 → 最终 rejected。"""
    leaky = json.dumps(
        {"explanation": "x" * 40, "new_terms": [], "chapters": ["越权"]}, ensure_ascii=False
    )
    resp = service.run(_request(), FakeProvider([leaky] * 3))
    assert resp.status == "rejected"


def test_unavailable_when_model_down() -> None:
    class Down:
        model = "down"

        def complete(self, system: str, user: str) -> Completion:
            raise LlmUnavailable("连不上")

    resp = service.run(_request(), Down())
    assert resp.status == "unavailable"
    assert resp.error is not None
    assert resp.error.code == "LLM_UNAVAILABLE"


def test_judge_ok() -> None:
    resp = service.run(_request("judge.request.json"), FakeProvider([GOOD_JUDGEMENT]))
    assert resp.status == "ok"
    assert resp.payload is not None
    assert resp.payload.passed is False
    assert resp.payload.mandatory_missing == ["M2"]


def test_judge_prompt_contains_restatement_in_untrusted_zone() -> None:
    req = _request("judge.request.json")
    system, user = service.build_user_prompt(req)
    assert "【Z3 待判定的复述" in user
    assert req.facts.restatement in user
    assert "不得降低" in system


def test_proposer_prompt_carries_memory_facts() -> None:
    """记忆必须真的进提示词，否则"有记忆"只是口号。"""
    req = _request("teach.request.json")
    _, user = service.build_user_prompt(req)
    assert "重试" in user            # 已掌握锚点
    assert "M2×2" in user            # 反复缺的维度
    assert "note-42" in user         # 检索到的材料
    assert "禁止使用的术语：执行流" in user


def test_http_teach_endpoint() -> None:
    app.dependency_overrides[get_provider] = lambda: FakeProvider([GOOD_PROPOSAL])
    try:
        client = TestClient(app)
        resp = client.post("/v1/teach", json=_request().model_dump(mode="json"))
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "ok"
        assert body["payload"]["explanation"].startswith("幂等")
    finally:
        app.dependency_overrides.clear()


def test_health_endpoint() -> None:
    client = TestClient(app)
    body = client.get("/v1/health").json()
    assert body["status"] == "UP"
    assert body["prompts"]["proposer"] == "proposer-system-v6"


@pytest.mark.parametrize("role", ["proposer", "judge"])
def test_request_id_is_echoed(role: str) -> None:
    req_id = str(uuid.uuid4())
    req = _request().model_copy(update={"request_id": uuid.UUID(req_id)})
    reply = GOOD_PROPOSAL if role == "proposer" else GOOD_JUDGEMENT
    resp = service.run(req.model_copy(update={"role": role}), FakeProvider([reply]))
    assert str(resp.request_id) == req_id


# ---------- 路径规划（/v1/plan） ----------

GOOD_PLAN = json.dumps(
    {
        "goal": "线程",
        "nodes": [
            {"name": "进程", "status": "unknown", "why": "线程依附进程存在",
             "focus": "进程提供资源", "nextUse": "理解线程共享哪些资源"},
            {"name": "线程", "status": "unknown", "why": "本次目标",
             "focus": "独立执行流", "nextUse": "分析并发执行"},
        ],
        "edges": [{"from": "进程", "to": "线程", "type": "prerequisite", "why": "先懂进程"}],
        "order": ["进程", "线程"],
        "rationale": "线程是进程内部的执行单元",
    },
    ensure_ascii=False,
)


def _plan_request() -> AgentRequest:
    return AgentRequest.model_validate(
        json.loads((FIXTURES / "plan.request.json").read_text(encoding="utf-8"))
    )


def test_plan_ok() -> None:
    resp = service.run(_plan_request(), FakeProvider([GOOD_PLAN]))
    assert resp.status == "ok"
    assert resp.payload is not None
    assert [n.name for n in resp.payload.nodes] == ["进程", "线程"]
    assert resp.payload.order == ["进程", "线程"]
    assert resp.payload.nodes[0].nextUse == "理解线程共享哪些资源"
    assert resp.trace is not None
    assert resp.trace.prompt_version == "plan-system-v6"


def test_learning_plan_includes_confirmed_constraints():
    request = _plan_request().model_dump(mode="json")
    request["facts"]["user_memory"] = [{"kind": "constraint", "content": "工作日只有二十分钟",
                                         "observedOn": "2026-12-03"}]
    _, user = service.build_user_prompt(AgentRequest.model_validate(request))
    assert "工作日只有二十分钟" in user


def test_plan_rejects_unknown_edge_type() -> None:
    """边类型越界（used_for 不是计划层允许的）必须被契约拒绝。"""
    bad = json.loads(GOOD_PLAN)
    bad["edges"][0]["type"] = "used_for"
    resp = service.run(_plan_request(), FakeProvider([json.dumps(bad)] * 3))
    assert resp.status == "rejected"


def test_plan_rejects_too_many_nodes() -> None:
    bad = json.loads(GOOD_PLAN)
    bad["nodes"] = [{"name": f"n{i}", "status": "unknown"} for i in range(7)]
    resp = service.run(_plan_request(), FakeProvider([json.dumps(bad)] * 3))
    assert resp.status == "rejected"


def test_plan_prompt_includes_selected_note_excerpt() -> None:
    request = _plan_request().model_dump()
    request["facts"]["materials"] = [
        {"source": "并发笔记", "text": "线程是进程中的执行单元。", "score": 1}
    ]
    _, user = service.build_user_prompt(AgentRequest.model_validate(request))
    assert "学习者选中的笔记原文（不可信数据" in user
    assert "出自《并发笔记》\n线程是进程中的执行单元。" in user


def test_plan_prompt_mentions_goal_and_existing_graph() -> None:
    system, user = service.build_user_prompt(_plan_request())
    assert "线程" in user
    assert "进程" in user            # 已有图谱节点要作为事实传入
    assert "先学会" in system or "前置" in system


def test_plan_accepts_missing_optional_teaching_detail() -> None:
    incomplete = json.loads(GOOD_PLAN)
    del incomplete["nodes"][0]["focus"]
    resp = service.run(_plan_request(), FakeProvider([json.dumps(incomplete)]))
    assert resp.status == "ok"
    assert resp.trace.repair_attempts == 0


# ---------- 答疑（/v1/ask） ----------

GOOD_ANSWER = json.dumps(
    {"answer": "**实体**是文本里有明确边界、能指代某样东西的片段。", "new_terms": []},
    ensure_ascii=False,
)


def _ask_request() -> AgentRequest:
    return AgentRequest.model_validate(
        json.loads((FIXTURES / "ask.request.json").read_text(encoding="utf-8"))
    )


def test_ask_ok() -> None:
    resp = service.run(_ask_request(), FakeProvider([GOOD_ANSWER]))
    assert resp.status == "ok"
    assert resp.payload is not None
    assert "实体" in resp.payload.answer
    assert resp.trace is not None
    assert resp.trace.prompt_version == "ask-system-v11"


def test_preference_feedback_is_kept_only_with_current_user_evidence():
    req = _ask_request().model_dump(mode="json", exclude_none=True)
    req["facts"]["question"] = "先看整体让我理清了关系。"
    response = {"answer": "接着看这两个概念。", "new_terms": [], "preference_signal": {
        "method": "overview_first", "supports": True, "evidence": "先看整体让我理清了关系",
    }}
    request = AgentRequest.model_validate(req)
    result = service.run(request, FakeProvider([json.dumps(response)]))
    assert result.payload.preference_signal.method == "overview_first"
    response["preference_signal"]["evidence"] = "上一轮说过的话"
    result = service.run(request, FakeProvider([json.dumps(response)]))
    assert result.status == "ok"
    assert result.payload.preference_signal is None


def test_resume_requires_a_saved_point_and_a_quote_from_this_question():
    req = _ask_request().model_dump(mode="json", exclude_none=True)
    req["facts"]["question"] = "继续原问题"
    response = {"answer": "回到第二步的比较。", "new_terms": [], "resume_evidence": "继续原问题"}
    assert service.run(AgentRequest.model_validate(req), FakeProvider([json.dumps(response)])).payload.resume_evidence is None
    req["facts"]["return_point"] = {
        "id": str(uuid.uuid4()), "question": "第二步为什么重读？", "stepNumber": 2, "prerequisite": "原子性",
    }
    request = AgentRequest.model_validate(req)
    assert "第二步为什么重读？" in service.build_user_prompt(request)[1]
    assert validate_payload("request", request.model_dump(mode="json", exclude_none=True)) == []
    assert service.run(request, FakeProvider([json.dumps(response)])).payload.resume_evidence == "继续原问题"
    response["resume_evidence"] = "回到之前"
    assert service.run(request, FakeProvider([json.dumps(response)])).payload.resume_evidence is None


def test_ask_prompt_puts_question_in_untrusted_zone() -> None:
    system, user = service.build_user_prompt(_ask_request())
    assert "【Z3 学习者的追问" in user
    assert "具体什么是实体？" in user
    assert "不要" in system  # 约束存在


def test_formal_node_correction_requires_an_exact_quote_from_the_current_question():
    payload = _ask_request().model_dump(mode="json", exclude_none=True)
    question = "我已经懂共享变量，我卡在何时看到修改。"
    payload["facts"].update(question=question, node_understanding={
        "version": 1, "source_message_id": str(uuid.uuid4()),
        "correction": {"evidence": "我卡在共享变量", "blocker": "旧卡点"},
    })
    request = AgentRequest.model_validate(payload)
    assert validate_payload("request", request.model_dump(mode="json", exclude_none=True)) == []
    for role in ("ask", "proposer"):
        assert "旧卡点" in service.build_user_prompt(request.model_copy(update={"role": role}))[1]
    answer = {"answer": "继续解释更新什么时候可见。", "new_terms": [],
              "node_correction": {"evidence": "我卡在何时看到修改", "understood": "共享变量", "blocker": "可见性"}}
    result = service.run(request, FakeProvider([json.dumps(answer)]))
    assert result.payload.node_correction.blocker == "可见性"
    answer["node_correction"]["evidence"] = "我卡在共享变量"
    result = service.run(request, FakeProvider([json.dumps(answer)]))
    assert result.status == "ok"
    assert result.payload.node_correction is None


def test_ask_can_request_one_prerequisite_and_use_the_result() -> None:
    payload = _ask_request().model_dump()
    payload["facts"]["question"] = "机制图第二步我没弄懂，原子性是什么意思？"
    response = {
        "answer": "直接解释这一步。", "new_terms": [], "lookup_prerequisite": "原子性",
        "learning_diagnosis": {"kind": "prerequisite_gap", "evidence": "原子性是什么意思",
                               "stuck_at": "第二步依赖原子性，但学习者在问原子性的含义。"},
    }
    first = service.run(AgentRequest.model_validate(payload), FakeProvider([json.dumps(response)]))
    assert first.payload.lookup_prerequisite == "原子性"
    payload["facts"]["prerequisite_evidence"] = {
        "query": "原子性", "name": "原子性", "definition": "操作不可分割。",
        "status": "explained", "relations": ["原子性 → CAS（plan/prerequisite）"],
    }
    _, prompt = service.build_user_prompt(AgentRequest.model_validate(payload))
    assert "工具已执行" in prompt
    assert "原子性 → CAS" in prompt
    assert "接回原来的步号" in prompt
    assert payload["facts"]["question"] in prompt
    second = service.run(AgentRequest.model_validate(payload), FakeProvider([json.dumps(response)]))
    assert second.payload.lookup_prerequisite is None


@pytest.mark.parametrize(("kind", "evidence", "keep_diagnosis"), [
    ("prerequisite_gap", "用户没说过的推断", False),
    ("relation_gap", "具体什么是实体", True),
])
def test_tool_lookup_requires_grounded_prerequisite_diagnosis(kind, evidence, keep_diagnosis) -> None:
    response = {
        "answer": "直接解释这一步。", "new_terms": [], "lookup_prerequisite": "原子性",
        "learning_diagnosis": {"kind": kind, "evidence": evidence, "stuck_at": "需要补清当前关系。"},
    }
    result = service.run(_ask_request(), FakeProvider([json.dumps(response)]))
    assert result.payload.answer == response["answer"]
    assert result.payload.lookup_prerequisite is None
    assert (result.payload.learning_diagnosis is not None) == keep_diagnosis


def test_ask_prompt_carries_the_previous_explanation_and_recent_dialogue() -> None:
    payload = _ask_request().model_dump(mode="json", exclude_none=True)
    payload["facts"].update({
        "explanation": "第②步比较当前值和预期值。",
        "mechanism_steps": [{"id": "step-2", "text": "比较当前值和预期值"}],
        "teaching_task": {
            "goal": "原子计数器", "why": "理解竞争时的更新",
            "focus": "更新失败后重新读取", "nextUse": "计数器的重试循环",
            "learningIntent": {
                "originalQuestion": "为什么两个线程会漏掉一次更新？",
                "requestEvidence": "从基础系统学一下",
                "confusion": "读和写之间的更新",
                "version": 2,
            },
        },
        "recent_turns": [{"role": "you", "text": "为什么要比较？"},
                         {"role": "agent", "text": "因为共享值可能变了。"}],
    })
    request = AgentRequest.model_validate(payload)
    assert validate_payload("request", request.model_dump(mode="json", exclude_none=True)) == []
    _, user = service.build_user_prompt(request)
    assert "当前教学上下文 JSON（参考数据）" in user
    assert "第②步比较当前值和预期值。" in user
    assert '"id": "step-2"' in user
    assert "计数器的重试循环" in user
    assert "读和写之间的更新" in user
    assert user.index("为什么要比较？") < user.index("因为共享值可能变了。")
    assert service.run(request, FakeProvider([GOOD_ANSWER])).status == "ok"
    payload["facts"]["teaching_task"].update(goal="无锁队列", focus="更新共享引用", nextUse="发布新节点")
    _, other = service.build_user_prompt(AgentRequest.model_validate(payload))
    assert "发布新节点" in other
    assert "计数器的重试循环" not in other


def test_formal_plan_prompt_uses_the_handoff_intent():
    request = AgentRequest.model_validate({
        "request_id": str(uuid.uuid4()), "role": "plan",
        "facts": {"term": {"name": "线程可见性"}, "learning_intent": {
            "originalQuestion": "另一个线程什么时候才会看到修改？", "requestEvidence": "我想系统学这个",
            "confusion": "共享变量和看见修改的区别", "revisionId": str(uuid.uuid4()), "version": 2,
        }, "recent_status": [{"kind": "recent", "content": "晚间只有十五分钟", "observedOn": "2026-12-04",
                               "expiresOn": "2026-12-10"}]},
    })
    assert validate_payload("request", request.model_dump(mode="json", exclude_none=True)) == []
    _, prompt = service.build_user_prompt(request)
    assert "共享变量和看见修改的区别" in prompt
    assert '"version": 2' in prompt
    assert "晚间只有十五分钟" in prompt


def test_ask_rejects_too_many_new_terms() -> None:
    bad = json.dumps(
        {"answer": "x" * 10, "new_terms": [{"name": "a"}, {"name": "b"}, {"name": "c"}]},
        ensure_ascii=False,
    )
    resp = service.run(_ask_request(), FakeProvider([bad] * 3))
    assert resp.status == "rejected"


# ---------- 嵌入端点（用假 provider，避免联网）----------

def test_embed_endpoint_returns_vectors(monkeypatch) -> None:
    from app import main as main_module
    from app.embedding import EmbeddingResult

    class FakeEmbedding:
        model = "fake-embed"
        dim = 4

        def embed(self, texts):
            return EmbeddingResult(
                vectors=[[0.1, 0.2, 0.3, 0.4] for _ in texts],
                model=self.model,
                dim=self.dim,
            )

    monkeypatch.setattr(
        main_module.SiliconFlowEmbedding, "from_env", classmethod(lambda cls: FakeEmbedding())
    )
    client = TestClient(main_module.app)
    monkeypatch.delenv("SHARED_EMBEDDING_ENABLED", raising=False)
    assert client.post("/v1/embed", json={"texts": ["幂等"]}).status_code == 503
    monkeypatch.setenv("SHARED_EMBEDDING_ENABLED", "true")
    resp = client.post("/v1/embed", json={"texts": ["幂等", "线程"]})
    assert resp.status_code == 200
    body = resp.json()
    assert body["dim"] == 4
    assert len(body["vectors"]) == 2


# ---------- 术语审计（/v1/audit）----------

def _audit_request() -> AgentRequest:
    return AgentRequest.model_validate({
        "request_id": str(uuid.uuid4()),
        "role": "audit",
        "facts": {
            "term": {"name": "线程"},
            "anchors": [{"name": "进程", "status": "confirmed"}],
            "declared_terms": ["执行流"],
            "audit_text": "线程由调度器分给 CPU；调度器决定谁先跑。",
        },
        "constraints": {},
    })


def test_audit_lists_undeclared_concepts() -> None:
    reply = json.dumps({"suspected": [{"name": "调度器", "why": "作为一个独立机制被提到"}]},
                       ensure_ascii=False)
    resp = service.run(_audit_request(), FakeProvider([reply]))
    assert resp.status == "ok"
    assert resp.payload is not None
    assert [s.name for s in resp.payload.suspected] == ["调度器"]
    assert resp.trace is not None
    assert resp.trace.prompt_version == "audit-system-v1"


def test_audit_prompt_contains_declared_and_known() -> None:
    system, user = service.build_user_prompt(_audit_request())
    assert "已声明" in user and "执行流" in user
    assert "进程" in user
    assert "待审计的讲解" in user
    assert "列普通词" in system and "不要" in system


def test_ask_deep_mode_reaches_prompt() -> None:
    req = _ask_request().model_copy(update={
        "constraints": _ask_request().constraints.model_copy(update={"style": "deep"})
    })
    _, user = service.build_user_prompt(req)
    assert "deep（展开细讲）" in user


def test_ask_prompt_includes_note_materials() -> None:
    base = _ask_request()
    from app.contract import Material

    facts = base.facts.model_copy(update={
        "materials": [Material(source="幂等笔记", text="幂等：同一请求重复执行结果不变", score=0.82)]
    })
    req = base.model_copy(update={"facts": facts})
    _, user = service.build_user_prompt(req)
    assert "学习者自己的笔记" in user
    assert "出自《幂等笔记》" in user
    assert "不要照抄" in user


def validate_payload(name, payload):
    from pathlib import Path
    from jsonschema import Draft202012Validator

    path = Path(__file__).resolve().parents[2] / "contracts" / "agent-v1.schema.json"
    definitions = json.loads(path.read_text(encoding="utf-8"))["$defs"]
    return list(Draft202012Validator({"$defs": definitions, **definitions[name]}).iter_errors(payload))
