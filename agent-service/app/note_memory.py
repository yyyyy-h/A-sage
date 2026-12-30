"""Extract evidence-backed memory from an authorized version of a personal note."""

import html
import json
import re
from datetime import date, timedelta
from typing import Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field

from .harness import Harness
from .memory_signal import DimensionLabels, MemoryKind, comparison_key, distinct_signals, semantic_key
from .provider import LlmProvider
from .prompts import PROFILE_ANALYSIS_ROLE
from .model_output import extract_json


class PreviousStatus(BaseModel):
    id: UUID
    topic: str
    content: str
    observedOn: date


class NoteMemoryRequest(BaseModel):
    title: str = Field(max_length=200)
    body: str = Field(max_length=200000)
    bodyFormat: Literal["markdown", "html"]
    noteDate: date
    savedDate: date
    previous: list[PreviousStatus] = Field(max_length=24)


class Signal(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    kind: MemoryKind
    dimensions: DimensionLabels | None = None
    topic: str = Field(min_length=1, max_length=80)
    content: str = Field(min_length=1, max_length=300)
    evidence: str = Field(min_length=2, max_length=240)
    observedOn: date
    expiresOn: date | None = None
    supersedes: UUID | None = None


class NoteMemoryResult(BaseModel):
    entries: list[Signal] = Field(max_length=12)


def extract(req: NoteMemoryRequest, provider: LlmProvider) -> NoteMemoryResult:
    body = req.body
    if req.bodyFormat == "html":
        body = html.unescape(re.sub(r"<[^>]*>", " ", body))
    body = " ".join(body.split())
    if not body:
        return NoteMemoryResult(entries=[])
    context = req.model_dump(mode="json", exclude={"body", "bodyFormat"})
    context["body"] = body
    previous = {entry.id: entry for entry in req.previous}

    def parse(raw: str) -> NoteMemoryResult:
        result = NoteMemoryResult.model_validate(extract_json(raw))
        for signal in result.entries:
            if signal.evidence not in body or signal.observedOn > req.savedDate:
                raise ValueError("Unsupported note evidence or date")
            if signal.kind != "recent":
                if signal.expiresOn or signal.supersedes:
                    raise ValueError("Long-term candidates cannot replace a recent status")
                continue
            signal.expiresOn = signal.expiresOn or signal.observedOn + timedelta(days=6)
            if signal.expiresOn < signal.observedOn:
                raise ValueError("Expiration precedes observation")
            if signal.supersedes:
                prior = previous.get(signal.supersedes)
                if prior is None or prior.observedOn > signal.observedOn or prior.topic != signal.topic:
                    raise ValueError("Status does not match an earlier observation")
        result.entries = distinct_signals(
            result.entries,
            lambda s: (s.kind, semantic_key(s.kind, s.content), s.observedOn, s.expiresOn, s.supersedes),
            lambda s: (len(s.evidence),),
        )
        # Different conclusions for a single write target still require correction.
        topics = {(s.kind, comparison_key(s.topic)) for s in result.entries}
        if len(topics) != len(result.entries):
            raise ValueError("Duplicate note memory topic")
        return result

    return Harness(provider).invoke(PROFILE_ANALYSIS_ROLE, "note-memory-v5", context, parse)
