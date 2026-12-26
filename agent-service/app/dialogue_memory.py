"""Compress older dialogue into source-backed entries scoped to the current topic."""

from dataclasses import dataclass
import re
from typing import Literal
from uuid import UUID

from pydantic import BaseModel, Field

from .context_budget import INPUT_BUDGET, turn_tokens
from .provider import LlmUnavailable
from .model_output import extract_json

RECENT_TARGET = 48_000
COMPRESSION_THRESHOLD = 64_000
SEGMENT_BUDGET = 16_000


class MemoryEntry(BaseModel):
    kind: Literal["correction", "goal", "blocker", "explanation"]
    status: Literal["stated", "hypothesis"]
    summary: str = Field(min_length=1, max_length=300)
    message_id: UUID
    quote: str = Field(min_length=2, max_length=180)


class SegmentOutput(BaseModel):
    entries: list[MemoryEntry] = Field(max_length=12)


@dataclass
class MemorySegment:
    message_ids: list[UUID]
    entries: list[MemoryEntry]


class MemoryStoreError(RuntimeError):
    pass


def _terms(text: str) -> set[str]:
    words = re.findall(r"[a-z0-9_]{2,}", text.lower())
    for part in re.findall(r"[\u3400-\u9fff]+", text):
        words.extend(part[i:i + 2] for i in range(len(part) - 1))
    return set(words)


def _recall(question: str, segments: list[MemorySegment]) -> list[MemoryEntry]:
    query = _terms(question)
    if not query:
        return []
    ranked = []
    for segment in segments:  # storage returns newest first
        for entry in segment.entries:
            overlap = len(query & _terms(entry.summary + " " + entry.quote))
            if overlap:
                ranked.append((overlap, entry.kind == "correction", entry))
    ranked.sort(key=lambda item: item[:2], reverse=True)
    return [entry for _, _, entry in ranked[:6]]


def _older_segment(history: list[dict], general=False) -> list[dict]:
    costs = [turn_tokens(turn) for turn in history]
    threshold = INPUT_BUDGET * 3 // 4 if general else COMPRESSION_THRESHOLD
    target = INPUT_BUDGET // 2 if general else RECENT_TARGET
    if sum(costs) <= threshold:
        return []
    recent = 0
    boundary = len(history)
    while boundary and recent < target:
        boundary -= 1
        recent += costs[boundary]
    segment = []
    used = 0
    for turn, cost in zip(history[:boundary], costs):
        if not turn.get("id") or (segment and used + cost > SEGMENT_BUDGET):
            break
        segment.append(turn)
        used += cost
    return segment


def prepare_node_memory(store, owner: UUID, request, harness) -> tuple[list[dict], list[dict], dict]:
    history = [turn.model_dump(mode="json") for turn in request.recent]
    if not request.conversationId or not request.topicId or not any(turn.get("id") for turn in history):
        return history, [], {}
    trace = {"status": "idle"}
    segments = []
    covered = set()
    try:
        key = (owner, request.conversationId, request.topicId)
        segments = store.read_dialogue_memory(*key)
        covered = {str(message) for segment in segments for message in segment.message_ids}
        pending = [turn for turn in history if turn.get("id") not in covered]
        older = _older_segment(pending, request.general)
        if older:
            sources = {UUID(turn["id"]): turn for turn in older}

            def parse(raw):
                result = SegmentOutput.model_validate(extract_json(raw))
                for entry in result.entries:
                    original = sources.get(entry.message_id)
                    if (not original or not entry.quote.strip() or entry.quote not in original["text"]
                            or (entry.status == "stated" and original["role"] != "you")
                            or (entry.kind == "correction" and original["role"] != "you")):
                        raise ValueError("Unverified memory source")
                return result.entries

            entries = harness.invoke("compression", "dialogue-memory-v1", {"messages": older}, parse)
            saved = store.save_dialogue_memory(*key, MemorySegment(list(sources), entries))
            segments.insert(0, saved)
            covered.update(str(message) for message in saved.message_ids)
            trace.update(status="compacted", first_message_id=str(saved.message_ids[0]),
                         last_message_id=str(saved.message_ids[-1]), compacted_messages=len(saved.message_ids))
    except (MemoryStoreError, ValueError, LlmUnavailable):
        trace["status"] = "degraded"

    recalled = _recall(request.text, segments)
    trace["recalled_message_ids"] = list(dict.fromkeys(str(entry.message_id) for entry in recalled))
    return ([turn for turn in history if turn.get("id") not in covered],
            [entry.model_dump(mode="json") for entry in recalled], trace)
