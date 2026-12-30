"""Background extraction of evidence-backed user memory from a saved conversation turn."""

from collections import Counter
from typing import Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .contract import RecentTurn
from .harness import Harness
from .memory_signal import DimensionLabels, MemoryKind, distinct_signals, semantic_key
from .prompts import PROFILE_ANALYSIS_ROLE
from .provider import DeepSeekProvider, LlmProvider
from .model_output import extract_json


class ProfileSource(BaseModel):
    id: UUID
    text: str = Field(min_length=1, max_length=800)


class AnalysisTurn(RecentTurn):
    id: UUID | None = None
    text: str = Field(min_length=1, max_length=5000)


class DialogueAnalysisRequest(BaseModel):
    text: str = Field(min_length=1, max_length=20000, pattern=r"\S")
    sourceMessageId: UUID
    recent: list[AnalysisTurn] = Field(default_factory=list, max_length=24)
    profileSources: list[ProfileSource] = Field(default_factory=list, max_length=12)
    userMemory: list[dict] = Field(default_factory=list, max_length=40)
    recentStatus: list[dict] = Field(default_factory=list, max_length=8)


class ProfileQuote(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    messageId: UUID
    quote: str = Field(min_length=2, max_length=240)


class ProfileInference(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    topic: str = Field(min_length=2, max_length=80)
    supporting: list[ProfileQuote] = Field(default_factory=list, max_length=2)


class MemorySignal(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    basis: Literal["self_statement", "contextual_pattern", "contextual_clue"]
    kind: MemoryKind
    dimensions: DimensionLabels | None = None
    content: str = Field(min_length=1, max_length=500)
    evidence: str = Field(min_length=2, max_length=240)
    explicit: bool = False
    revises: UUID | None = None
    inference: ProfileInference | None = None

    def validate_evidence(self, request: DialogueAnalysisRequest) -> str | None:
        if self.evidence not in request.text:
            return "current_quote"
        if self.inference is not None:
            if self.kind != "tendency" or self.explicit or self.basis != "contextual_pattern":
                return "basis"
        elif self.basis != "self_statement" and not (
            self.kind == "recent" and self.basis == "contextual_clue" and not self.explicit
        ):
            return "basis"

        if self.revises:
            prior = next((item for item in [*request.userMemory, *request.recentStatus]
                          if str(self.revises) == str(item.get("memoryId"))
                          and item.get("preliminary") and item.get("kind") == self.kind), None)
            if prior is None or self.kind not in {"recent", "tendency"}:
                return "revision"
            if self.kind == "tendency":
                if not self.inference or not prior.get("profileTopic"):
                    return "revision"
                self.inference.topic = prior["profileTopic"]

        if self.inference is None:
            return None
        allowed = {source.id: source.text for source in request.profileSources}
        seen_messages = {request.sourceMessageId}
        seen_quotes = {self.evidence}
        for item in self.inference.supporting:
            if (item.quote in seen_quotes or item.messageId in seen_messages
                    or item.quote not in allowed.get(item.messageId, "")):
                return "supporting_quote"
            seen_messages.add(item.messageId)
            seen_quotes.add(item.quote)
        return None


class AnalysisDiagnostics(BaseModel):
    proposed: int
    accepted: int
    rejected: int
    reasons: dict[str, int]


class DialogueAnalysisResult(BaseModel):
    memorySignals: list[MemorySignal]
    diagnostics: AnalysisDiagnostics
    reviewStatus: Literal["not_needed", "completed", "failed"] = "not_needed"
    stableIndices: list[int] = Field(default_factory=list)


def analyze_dialogue(req: DialogueAnalysisRequest, provider: LlmProvider) -> DialogueAnalysisResult:
    if isinstance(provider, DeepSeekProvider) and not provider.compatible:
        provider = DeepSeekProvider(provider.api_key, provider.model, provider.base_url, provider.timeout,
                                    thinking=False, temperature=0)

    def parse(raw: str) -> DialogueAnalysisResult:
        result = extract_json(raw)
        if not isinstance(result, dict) or not isinstance(result.get("memorySignals"), list):
            raise ValueError("Expected memorySignals array")
        proposals = result["memorySignals"]
        accepted = []
        reasons = Counter()
        if len(proposals) > 4:
            reasons["limit"] = len(proposals) - 4
        for proposal in proposals[:4]:
            try:
                signal = MemorySignal.model_validate(proposal)
            except ValidationError:
                reasons["format"] += 1
                continue
            if reason := signal.validate_evidence(req):
                reasons[reason] += 1
            else:
                accepted.append(signal)
        unique = distinct_signals(
            accepted,
            lambda s: (s.kind, semantic_key(s.kind, s.content), s.revises),
            lambda s: (s.explicit, s.basis == "self_statement",
                       len(s.inference.supporting) if s.inference else 0),
        )
        if len(unique) < len(accepted):
            reasons["duplicate"] = len(accepted) - len(unique)
        accepted = unique
        return DialogueAnalysisResult(memorySignals=accepted, diagnostics=AnalysisDiagnostics(
            proposed=len(proposals), accepted=len(accepted), rejected=sum(reasons.values()), reasons=dict(reasons)))

    result = Harness(provider).invoke(PROFILE_ANALYSIS_ROLE, "profile-analysis-dialogue-v2",
                                    req.model_dump(mode="json"), parse)

    candidates = {str(i): s.model_dump(mode="json") for i, s in enumerate(result.memorySignals)
                  if s.inference and len(s.inference.supporting) == 2}
    if not candidates:
        return result

    def review(raw: str) -> list[int]:
        approved = extract_json(raw)["stable"]
        if not isinstance(approved, list) or any(type(i) is not int or str(i) not in candidates for i in approved):
            raise ValueError("Unexpected pattern review")
        return approved

    try:
        result.stableIndices = Harness(provider).invoke(
            PROFILE_ANALYSIS_ROLE, "profile-pattern-review-v1",
            {**req.model_dump(mode="json"), "candidates": candidates}, review)
        result.reviewStatus = "completed"
    except Exception:
        result.reviewStatus = "failed"
        # A failed optional review must never elevate or discard the original clues.
        result.stableIndices = []
    return result
