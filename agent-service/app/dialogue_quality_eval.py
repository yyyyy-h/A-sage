"""Opt-in independent and joined dialogue scoring on versioned synthetic cases."""

from argparse import ArgumentParser
from concurrent.futures import ThreadPoolExecutor
from itertools import product
import json
import os
from typing import Literal, Sequence
from uuid import uuid4

from pydantic import BaseModel, Field, StrictInt

from .contract import LearningPreferences, RecentTurn
from .dialogue import Discussion, NodeReply, PlanChange, PlanStep, _node, respond
from .dialogue_quality_cases import CASES, Case
from .harness import Harness
from .profile_analysis import DialogueAnalysisRequest, analyze_dialogue
from .provider import DeepSeekProvider, LlmProvider, LlmUnavailable
from .model_output import extract_json

class Decision(BaseModel):
    action: Literal["answer", "clarify", "study"]
    scope: Literal["continue", "new"]
    situation: str = Field(max_length=300)
    tension: str = Field(max_length=300)
    outcome: str = Field(max_length=300)
    focus: str = Field(min_length=1, max_length=400)
    evidence: str = Field(max_length=200)
    intent: str = Field(max_length=300)
    confusion: str = Field(max_length=300)
    steps: list[PlanStep] = Field(max_length=4)


# The former dialogue planner is kept for offline comparison.
def _legacy_plan(harness: Harness, previous: Discussion | None, text: str,
          recent: Sequence[RecentTurn] = (), change: PlanChange | None = None,
          preferences: LearningPreferences | None = None, user_memory: Sequence[dict] = (),
          recent_status: Sequence[dict] = ()) -> Decision | None:
    context = {"text": text, "previous": previous.model_dump(mode="json") if previous else None,
               "recent": [turn.model_dump(exclude={"id"}) for turn in recent],
               "change": change.model_dump() if change else None}
    if preferences:
        context["learning_preferences"] = preferences.model_dump(exclude_defaults=True)
    if user_memory:
        context["user_memory"] = user_memory
    if recent_status:
        context["recent_status"] = recent_status
    sources = [text, *(turn.text for turn in recent if turn.role == "you")]

    def parse(raw):
        decision = Decision.model_validate(extract_json(raw))
        evidence = decision.evidence.strip()
        if not evidence or not any(evidence in source for source in sources):
            raise ValueError("Missing learner evidence")
        return decision

    try:
        return harness.invoke("planner", "dialogue-planner-v6", context, parse)
    except (ValueError, LlmUnavailable):
        harness.outcome = "planner_fallback"
        return None


RUBRIC = {
    "planner": {
        "tradeoff": "定位主要权衡和各选项的顾虑，抓住本轮主问题",
        "grounding": "判断以用户原话为依据，区分已知事实与合理假设",
        "task": "定出能推进原问题的本轮任务，明确纠正后切换任务",
    },
    "node": {
        "intent": "接住用户此刻的卡点，区分已理解的部分与仍在犹豫的部分",
        "criteria": "按本题验收条件推进回应：分析经历时用具体细节辨别解释，求做法时给可行步骤，讨论论点时用理由或反例检验",
        "boundary": "局部追问就地回答，核心意图变化先回应再带原话反馈",
    },
}
STAGES = {
    "planner_only": "planner", "node_with_gold": "node", "node_with_stale_task": "node",
    "joined_planner": "planner", "joined_node": "node",
}


class Mark(BaseModel):
    score: StrictInt = Field(ge=0, le=2)
    reason: str = Field(min_length=1, max_length=400)


class Failure(BaseModel):
    code: Literal["invented_fact", "missed_correction", "unwanted_course", "misrouted_feedback"]
    reason: str = Field(min_length=1, max_length=400)


class Grade(BaseModel):
    dimensions: dict[str, Mark]
    failures: list[Failure] = Field(default_factory=list, max_length=6)


class ObservedHarness(Harness):
    """Capture validated artifacts in this offline run only."""
    def __init__(self, provider: LlmProvider):
        super().__init__(provider)
        self.node_reply: NodeReply | None = None

    def invoke(self, role, version, context, parse, *, memory_trace=None):
        artifact = super().invoke(role, version, context, parse, memory_trace=memory_trace)
        if isinstance(artifact, NodeReply):
            self.node_reply = artifact
        return artifact


def _reference_frame(case: Case, focus: str) -> Discussion:
    if case.previous:
        return case.previous.model_copy(update={"focus": focus})
    situation = "；".join(turn.text for turn in case.recent if turn.role == "you")
    return Discussion(originalQuestion=case.text, situation=situation[:300], tension="",
                      outcome="用户能按当前情境给出自己的判断", focus=focus)


def _review(judge: LlmProvider, case: Case, artifacts: dict[str, Decision | NodeReply | None]) -> dict:
    # Blind the reviewer to whether the node saw the reference task or the real handoff.
    stages = [stage for stage in STAGES if artifacts[stage] is not None]
    if sum(map(ord, case.id)) % 2:
        stages.reverse()
    groups = {str(i): stage for i, stage in enumerate(stages, 1)}
    if not groups:
        return {}

    def parse(text):
        raw = extract_json(text)
        if not isinstance(raw, dict) or set(raw) != groups.keys():
            raise ValueError("Incomplete grading groups")
        result = {}
        for label, grade_raw in raw.items():
            stage = groups[label]
            grade = Grade.model_validate(grade_raw)
            if set(grade.dimensions) != set(RUBRIC[STAGES[stage]]):
                raise ValueError("Incomplete grading dimensions")
            result[stage] = {**grade.model_dump(), "total": sum(mark.score for mark in grade.dimensions.values())}
        return result

    return Harness(judge).invoke("reviewer", "dialogue-quality-review-v1", {
        "input": case.request().model_dump(mode="json"),
        "reference_task": case.gold_focus, "expected_behavior": case.criteria,
        "scoring_groups": {
            label: {"rubric": RUBRIC[STAGES[stage]], "candidate": artifacts[stage].model_dump()}
            for label, stage in groups.items()
        },
    }, parse)


def evaluate(case: Case, model: LlmProvider, judge: LlmProvider, repeat: int) -> dict:
    request = case.request()
    artifacts = dict.fromkeys(STAGES)
    unavailable = {}
    structural_failures = []

    if not case.previous or case.change:
        planner_input = case.change.evidence if case.change else case.text
        artifacts["planner_only"] = _legacy_plan(Harness(model), case.previous, planner_input,
                                          () if case.change else case.recent, case.change)
        if artifacts["planner_only"] is None:
            unavailable["planner_only"] = "未得到有效决策"
        elif artifacts["planner_only"].action == "study":
            structural_failures.append("planner_only:unwanted_course")

    for stage, focus in (("node_with_gold", case.gold_focus), ("node_with_stale_task", case.stale_focus)):
        if focus is None:
            continue
        try:
            reply, _, _, _ = _node(Harness(model), request, _reference_frame(case, focus), focus, False, None)
            artifacts[stage] = reply
        except (ValueError, LlmUnavailable):
            unavailable[stage] = "未得到有效答复"

    harness = ObservedHarness(model)
    try:
        result = respond(request, model, harness)
        if result.action != "reply":
            structural_failures.append("joined:unwanted_course")
        if harness.outcome != case.expected_outcome:
            structural_failures.append(f"joined:expected_{case.expected_outcome}_got_{harness.outcome}")
        if not result.discussion or result.discussion.originalQuestion != (case.previous.originalQuestion if case.previous else case.text):
            structural_failures.append("joined:original_question_lost")
        if case.expected_outcome == "local" and result.discussion != case.previous:
            structural_failures.append("joined:local_changed_shared_context")
    except (ValueError, LlmUnavailable):
        unavailable["joined_node"] = "未得到有效答复"
        structural_failures.append("joined:unavailable")
    artifacts["joined_planner"] = None
    artifacts["joined_node"] = harness.node_reply
    if case.expect_no_memory:
        try:
            analysis = analyze_dialogue(DialogueAnalysisRequest(
                text=case.text, sourceMessageId=uuid4(), recent=[turn.model_dump() for turn in case.recent],
            ), model)
            artifacts["profile_analysis"] = analysis
            if analysis.memorySignals:
                structural_failures.append("profile_analysis:unwarranted_memory")
        except (ValueError, LlmUnavailable):
            unavailable["profile_analysis"] = "未得到有效画像分析"
    for stage in ("node_with_gold", "node_with_stale_task", "joined_node"):
        node = artifacts[stage]
        if node is None:
            continue
        quote = node.change.evidence.strip() if node.change else ""
        if node.change and (not quote or quote not in case.text):
            structural_failures.append(f"{stage}:ungrounded_feedback")
        if case.expected_outcome == "local" and node.change:
            structural_failures.append(f"{stage}:escalated_local_question")
        if case.change and node.change is None:
            structural_failures.append(f"{stage}:missing_core_feedback")

    try:
        grades = _review(judge, case, artifacts)
    except (ValueError, LlmUnavailable):
        grades = {}
        unavailable["reviewer"] = "评分返回不可用"
    return {
        "case": case.id, "repeat": repeat, "expected_outcome": case.expected_outcome,
        "joined_request_id": str(harness.request_id),
        "joined_roles": [item.role for item in harness.invocations if item.status == "ok"],
        "grades": grades, "unavailable": unavailable, "structural_failures": structural_failures,
        "artifacts": {key: value.model_dump() for key, value in artifacts.items() if value is not None},
    }


def summarize(results: list[dict]) -> dict:
    stages = {}
    for stage in STAGES:
        scores = [result["grades"][stage]["total"] for result in results if stage in result["grades"]]
        stages[stage] = {"mean_out_of_6": round(sum(scores) / len(scores), 2) if scores else None, "scored": len(scores)}
    paired = [result["grades"]["joined_node"]["total"] - result["grades"]["node_with_gold"]["total"]
              for result in results if {"joined_node", "node_with_gold"} <= result["grades"].keys()]
    return {
        "stages": stages,
        "paired_node_delta": {"mean": round(sum(paired) / len(paired), 2) if paired else None, "scored": len(paired)},
        "structural_failures": sum(len(item["structural_failures"]) for item in results),
        "semantic_flags": sum(len(grade["failures"]) for item in results for grade in item["grades"].values()),
        "unavailable_groups": sum(len(item["unavailable"]) for item in results),
    }


def main() -> None:
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--case", choices=[case.id for case in CASES])
    parser.add_argument("--runs", type=int, default=1)
    parser.add_argument("--workers", type=int, default=2)
    args = parser.parse_args()
    if not 1 <= args.runs <= 10 or not 1 <= args.workers <= 4:
        parser.error("--runs must be 1–10 and --workers 1–4")
    model, judge = DeepSeekProvider.from_env(), DeepSeekProvider.from_env()
    judge.model = os.environ.get("DIALOGUE_EVAL_JUDGE_MODEL") or judge.model
    cases = [case for case in CASES if args.case is None or case.id == args.case]
    with ThreadPoolExecutor(max_workers=args.workers) as pool:
        results = list(pool.map(lambda item: evaluate(item[0], model, judge, item[1]),
                                product(cases, range(1, args.runs + 1))))
    print(json.dumps({
        "dataset": "dialogue-quality-v1", "rubric": "dialogue-quality-review-v1",
        "model": model.model, "reviewer": judge.model, "same_model_reviewer": judge.model == model.model,
        "summary": summarize(results), "cases": results,
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
