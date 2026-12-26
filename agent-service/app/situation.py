"""Short-lived synthesis. No profile writes or tool permissions."""
from datetime import date
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, StrictInt

from .harness import Harness
from .prompts import PROFILE_ANALYSIS_ROLE
from .provider import LlmProvider
from .model_output import extract_json


class Source(BaseModel):
    sourceRef: str | None = Field(default=None, min_length=1, max_length=64)
    kind: Literal["note", "dialogue", "chief", "calendar", "change", "reflection"]
    day: date
    text: str = Field(min_length=1, max_length=4000)


class Snapshot(BaseModel):
    today: date
    sources: list[Source] = Field(min_length=1, max_length=120)


class Citation(BaseModel):
    model_config = ConfigDict(extra="forbid")
    index: StrictInt
    quote: str = Field(min_length=2, max_length=100, pattern=r"\S")


class Insight(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: Literal["focus", "open", "change", "tension"]
    text: str = Field(min_length=4, max_length=140, pattern=r"\S")
    evidence: list[Citation] = Field(min_length=1, max_length=3)


class Situation(BaseModel):
    model_config = ConfigDict(extra="forbid")
    items: list[Insight] = Field(max_length=8)


def synthesize(snapshot: Snapshot, provider: LlmProvider) -> Situation:
    def parse(raw):
        result = Situation.model_validate(extract_json(raw))
        seen = set()
        for item in result.items:
            if item.text.strip() in seen:
                raise ValueError("Duplicate insight")
            seen.add(item.text.strip())
            roots = set()
            for ref in item.evidence:
                if not 0 <= ref.index < len(snapshot.sources) or ref.quote not in snapshot.sources[ref.index].text:
                    raise ValueError("Unverified evidence")
                roots.add(snapshot.sources[ref.index].sourceRef or ref.index)
            if item.kind in ("change", "tension") and len(roots) < 2:
                raise ValueError("Comparison requires independent evidence")
        return result

    data = snapshot.model_dump(mode="json")
    groups = {}
    for index, row in enumerate(data["sources"]):
        row["index"] = index
        root = row.pop("sourceRef")
        row["sourceGroup"] = groups.setdefault(root or index, index)
    return Harness(provider).invoke(PROFILE_ANALYSIS_ROLE, "profile-situation-v2", data, parse)
