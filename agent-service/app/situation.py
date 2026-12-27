"""Short-lived synthesis. No profile writes or tool permissions."""
from datetime import date
import re
import unicodedata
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


def _episode(source: Source):
    """Conservative match for a single dated entry. Never join by topic alone."""
    if source.kind not in {"note", "dialogue", "chief", "reflection"}:
        return None
    text = source.text.split(" · ", 1)[-1] if source.kind == "note" else source.text
    text = unicodedata.normalize("NFKC", text).strip().casefold().rstrip("。.!?")
    if not text or len(text) > 240 or re.search(r"[\n。!?;]|另一次|第二次|又一次|昨天|明天", text):
        return None
    text = re.sub(r"\s+", " ", text)
    times = list(re.finditer(r"(?<!\d)([01]?\d|2[0-3]):([0-5]\d)(?!\d)", text))
    if len(times) == 1 and not re.search(r"月|日|\d[-/]\d|上午|下午|晚上|凌晨", text):
        # Require the same named activity, including its object, after the clock.
        clock = times[0]
        prefix = text[:clock.start()].strip()
        tail = text[clock.end():].strip()
        if prefix in {"", "我", "今天", "我今天", "今天我"}:
            match = re.fullmatch(r"(?:参加了?|进行了?|完成了?|去了?)?([^,]{2,32}?(?:面试|答辩|会议|考试|汇报|评审))(?:[, ].*)?", tail)
            if match:
                return source.day, int(clock[1]), clock[2], match[1]
    if len(text) >= 12:
        return source.day, text
    return None


def source_groups(snapshot: Snapshot):
    roots, episodes, groups = {}, {}, []
    for index, source in enumerate(snapshot.sources):
        root = source.sourceRef or index
        episode = _episode(source)
        group = roots.setdefault(root, index)
        if episode is not None:
            group = episodes.setdefault(episode, group)
        groups.append(group)
    return groups


def synthesize(snapshot: Snapshot, provider: LlmProvider) -> Situation:
    groups = source_groups(snapshot)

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
                roots.add(groups[ref.index])
            if item.kind in ("change", "tension") and len(roots) < 2:
                raise ValueError("Comparison requires independent evidence")
        return result

    data = snapshot.model_dump(mode="json")
    for index, row in enumerate(data["sources"]):
        row["index"] = index
        row.pop("sourceRef")
        row["sourceGroup"] = groups[index]
    return Harness(provider).invoke(PROFILE_ANALYSIS_ROLE, "profile-situation-v3", data, parse)
