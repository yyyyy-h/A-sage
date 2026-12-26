"""契约模型：与 contracts/agent-v1.schema.json 一一对应。

这份文件是 Python 侧对契约的**类型化视图**；真正的校验仍以 JSON Schema 为准
（两端共用同一份 schema 文件，避免各写各的）。
"""

from __future__ import annotations

import uuid
from typing import Annotated, Literal

from pydantic import BaseModel, Field

Role = Literal["proposer", "judge", "plan", "ask", "audit", "note", "diagram"]

TermStatus = Literal[
    "unknown", "queued", "explained", "judging", "blocked",
    "confirmed", "declared_known", "parked",
]

Dimension = Literal["M1", "M2", "M3", "B1", "B2"]


class TermRef(BaseModel):
    name: str = Field(min_length=1, max_length=200)
    status: TermStatus


class Gap(BaseModel):
    dimension: Dimension
    count: int = Field(ge=0)


class Material(BaseModel):
    source: str = Field(min_length=1)
    text: str = Field(min_length=1, max_length=4000)
    score: float | None = None


class TermFact(BaseModel):
    name: str = Field(min_length=1, max_length=200)
    definition: str | None = Field(default=None, max_length=5000)


class RecentTurn(BaseModel):
    role: Literal["you", "agent"]
    text: str = Field(min_length=1, max_length=800)


class LearningIntent(BaseModel):
    originalQuestion: str = Field(max_length=2000)
    intent: str = Field(default="", max_length=300)
    tension: str = Field(default="", max_length=300)
    confusion: str = Field(default="", max_length=300)
    outcome: str = Field(default="", max_length=300)
    evidence: str = Field(default="", max_length=200)
    requestEvidence: str = Field(max_length=200)
    previousGoal: str | None = Field(default=None, max_length=200)
    previousIntent: str | None = Field(default=None, max_length=300)
    revisionId: uuid.UUID | None = None
    sourceMessageId: uuid.UUID | None = None
    version: int | None = Field(default=None, ge=1)


class PreferenceSignal(BaseModel):
    method: Literal["overview_first", "example_first", "shared_example", "step_by_step", "prerequisites_on_demand"]
    supports: bool = Field(strict=True)
    evidence: str = Field(min_length=2, max_length=200)

    def grounded(self, text: str) -> bool:
        quote = self.evidence.strip()
        return len(quote) >= 2 and quote in text


class LearningPreferences(BaseModel):
    structure: str = Field(default="", max_length=300)
    examples: str = Field(default="", max_length=300)
    pace: str = Field(default="", max_length=300)


class TeachingTask(BaseModel):
    goal: str = Field(max_length=200)
    why: str = Field(max_length=300)
    focus: str = Field(max_length=300)
    nextUse: str = Field(max_length=300)
    learningIntent: LearningIntent | None = None


class NodeCorrection(BaseModel):
    evidence: str = Field(min_length=2, max_length=200, pattern=r"\S")
    understood: str = Field(default="", max_length=300)
    blocker: str = Field(min_length=1, max_length=300, pattern=r"\S")


class NodeUnderstanding(BaseModel):
    version: int = Field(ge=1)
    source_message_id: uuid.UUID
    correction: NodeCorrection


class MechanismStep(BaseModel):
    id: str = Field(pattern=r"^step-[1-6]$")
    text: str = Field(min_length=1, max_length=500)


class PrerequisiteEvidence(BaseModel):
    query: str = Field(min_length=1, max_length=100)
    name: str = Field(max_length=200)
    definition: str = Field(max_length=1000)
    status: str = Field(max_length=30)
    relations: list[str] = Field(max_length=6)


class ReturnPoint(BaseModel):
    id: uuid.UUID
    question: str = Field(min_length=1, max_length=2000)
    stepNumber: int | None = Field(default=None, ge=1, le=6)
    prerequisite: str = Field(min_length=1, max_length=100)


class PlanningDependency(BaseModel):
    from_: str = Field(alias="from", max_length=200)
    to: str = Field(max_length=200)
    type: Literal["prerequisite"]


class PlanningEvidence(BaseModel):
    goal: str = Field(max_length=200)
    terms: list[TermRef] = Field(max_length=17)
    dependencies: list[PlanningDependency] = Field(max_length=16)


class UserMemoryFact(BaseModel):
    preliminary: bool = False
    kind: Literal["preference", "constraint", "interest", "tendency", "recent"]
    content: str = Field(min_length=1, max_length=500)
    observedOn: str
    expiresOn: str | None = None
    noteId: uuid.UUID | None = None
    noteTitle: str | None = None


class Facts(BaseModel):
    term: TermFact
    anchors: list[TermRef] = Field(default_factory=list, max_length=32)
    prerequisites: list[TermRef] = Field(default_factory=list, max_length=32)
    gaps: list[Gap] = Field(default_factory=list, max_length=16)
    materials: list[Material] = Field(default_factory=list, max_length=8)
    restatement: str | None = Field(default=None, max_length=5000)
    question: str | None = Field(default=None, max_length=2000)
    recent_turns: list[RecentTurn] = Field(default_factory=list, max_length=8)
    teaching_task: TeachingTask | None = None
    learning_intent: LearningIntent | None = None
    learning_preferences: LearningPreferences | None = None
    user_memory: list[UserMemoryFact] = Field(default_factory=list, max_length=40)
    recent_status: list[UserMemoryFact] = Field(default_factory=list, max_length=8)
    node_understanding: NodeUnderstanding | None = None
    return_point: ReturnPoint | None = None
    planning_evidence: PlanningEvidence | None = None
    mechanism_steps: list[MechanismStep] = Field(default_factory=list, max_length=6)
    prerequisite_evidence: PrerequisiteEvidence | None = None
    revision_feedback: str | None = Field(default=None, max_length=2000)
    audit_text: str | None = Field(default=None, max_length=6000)
    explanation: str | None = Field(default=None, max_length=6000)
    include_mind_map: bool = False
    declared_terms: list[str] = Field(default_factory=list, max_length=10)


class Constraints(BaseModel):
    max_new_terms: int = Field(default=2, ge=0, le=5)
    forbidden_terms: list[str] = Field(default_factory=list, max_length=200)
    style: Literal["minimal", "example_first", "contrast", "deep"] | None = None
    max_explanation_chars: int | None = Field(default=None, ge=80, le=4000)


class AgentRequest(BaseModel):
    request_id: uuid.UUID
    role: Role
    locale: str = "zh-CN"
    facts: Facts
    constraints: Constraints = Field(default_factory=Constraints)


class DeclaredTerm(BaseModel):
    name: str = Field(min_length=1, max_length=200)
    definition: str | None = Field(default=None, max_length=1000)


class Proposal(BaseModel):
    model_config = {"extra": "forbid"}
    explanation: str = Field(min_length=20, max_length=4000)
    new_terms: list[DeclaredTerm] = Field(default_factory=list, max_length=2)


class Judgement(BaseModel):
    passed: bool
    mandatory_missing: list[str]
    bonus_missing: list[str]
    feedback: str = Field(max_length=500)


class PlanNode(BaseModel):
    name: str = Field(min_length=1, max_length=200)
    status: TermStatus
    why: str | None = Field(default=None, max_length=300)
    focus: str | None = Field(default=None, max_length=300)
    nextUse: str | None = Field(default=None, max_length=300)


class PlanEdge(BaseModel):
    from_: str = Field(alias="from", min_length=1, max_length=200)
    to: str = Field(min_length=1, max_length=200)
    type: Literal["prerequisite", "part_of", "derived_from"]
    why: str | None = Field(default=None, max_length=300)


class PlanProposal(BaseModel):
    goal: str = Field(min_length=1, max_length=200)
    nodes: list[PlanNode] = Field(max_length=6)
    edges: list[PlanEdge] = Field(default_factory=list, max_length=10)
    order: list[str] = Field(default_factory=list, max_length=6)
    rationale: str | None = Field(default=None, max_length=500)


class LearningDiagnosis(BaseModel):
    kind: Literal["check_inference", "causal_gap", "relation_gap", "prerequisite_gap", "unclear"]
    evidence: str = Field(min_length=2, max_length=120)
    stuck_at: str = Field(min_length=1, max_length=200)


class Answer(BaseModel):
    answer: str = Field(min_length=2, max_length=4000)
    new_terms: list[DeclaredTerm] = Field(default_factory=list, max_length=2)
    lookup_prerequisite: str | None = Field(default=None, min_length=1, max_length=100)
    learning_diagnosis: LearningDiagnosis | None = None
    node_correction: NodeCorrection | None = None
    resume_evidence: str | None = Field(default=None, min_length=2, max_length=120)
    preference_signal: PreferenceSignal | None = None


class SuspectedTerm(BaseModel):
    name: str = Field(min_length=1, max_length=200)
    why: str | None = Field(default=None, max_length=200)


class AuditResult(BaseModel):
    suspected: list[SuspectedTerm] = Field(default_factory=list, max_length=5)


class NoteConcept(BaseModel):
    name: str = Field(min_length=1, max_length=200)
    definition: str | None = Field(default=None, max_length=1000)


class NoteRelation(BaseModel):
    from_: str = Field(alias="from", min_length=1, max_length=200)
    to: str = Field(min_length=1, max_length=200)
    type: Literal["prerequisite", "part_of", "derived_from", "used_for",
                  "contrast", "causes", "instance_of", "equivalent_to"]
    why: str | None = Field(default=None, max_length=200)


class MindMapBranch(BaseModel):
    label: str = Field(min_length=1, max_length=48, pattern=r"\S")
    items: list[Annotated[str, Field(min_length=1, max_length=90, pattern=r"\S")]] = Field(min_length=1, max_length=4)


class MindMap(BaseModel):
    topic: str = Field(min_length=1, max_length=72, pattern=r"\S")
    branches: list[MindMapBranch] = Field(min_length=2, max_length=6)


class NoteResult(BaseModel):
    title: str = Field(min_length=2, max_length=200)
    body: str = Field(min_length=20, max_length=8000)
    concepts: list[NoteConcept] = Field(default_factory=list, max_length=6)
    relations: list[NoteRelation] = Field(default_factory=list, max_length=8)
    mindMap: MindMap | None = None


class Usage(BaseModel):
    tokens_in: int = Field(default=0, ge=0)
    tokens_out: int = Field(default=0, ge=0)
    latency_ms: int = Field(default=0, ge=0)


class ModelCall(BaseModel):
    role: Literal["study_plan", "node", "note"]
    tokens_in: int = Field(ge=0)
    tokens_out: int = Field(ge=0)
    cached_tokens: int | None = Field(default=None, ge=0)


class Trace(BaseModel):
    prompt_version: str
    model: str
    context_hash: str
    repair_attempts: int = Field(default=0, ge=0)


class ErrorBody(BaseModel):
    code: str
    message: str


class AgentResponse(BaseModel):
    request_id: uuid.UUID
    status: Literal["ok", "rejected", "unavailable"]
    payload: Proposal | Judgement | PlanProposal | Answer | AuditResult | NoteResult | None = None
    error: ErrorBody | None = None
    usage: Usage | None = None
    model_calls: list[ModelCall] = Field(default_factory=list)
    trace: Trace | None = None
    tool_trace: dict | None = None
    expanded_prerequisite: str | None = None
    graph_match: bool = False
    tool_materials: list[dict] = Field(default_factory=list)
    baseline_plan: PlanProposal | None = None
