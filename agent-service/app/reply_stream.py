"""Decode the leading public reply field without exposing the rest of the model envelope."""

import json
import re
from typing import Callable

_CHANGE = re.compile(r'\s*(?:```(?:json)?\s*)?\{\s*"change"\s*:\s*')
_FIELD = re.compile(r'\s*,\s*"([a-zA-Z]+)"\s*:\s*')
_SPECIAL = re.compile(r'["\\]')
_REPLY_CHANGES = ("intent", "tension", "core_confusion", "progress", "new_topic")
_REPLY_METADATA = (
    "approach", "local", "correction", "preferenceSignal", "memorySignals", "memorySignal",
    "memoryNoteIds", "newTerms", "resumeEvidence", "declaredTerms",
)
_DECODER = json.JSONDecoder()


class ReplyStream:
    def __init__(self, emit: Callable[[str | None], None], on_stage: Callable[[str], None] | None = None):
        self.on_stage = on_stage
        self.emit = emit
        self.pending = ""
        self.checked_change = False
        self.started = False
        self.closed = False
        self.visible = False

    def feed(self, chunk: str) -> None:
        if self.closed:
            return
        self.pending += chunk
        if not self.started and not self._find_answer():
            return
        output = []
        while self.pending and not self.closed:
            special = _SPECIAL.search(self.pending)
            end = special.start() if special else len(self.pending)
            if end:
                output.append(self.pending[:end])
                self.pending = self.pending[end:]
                continue
            if self.pending[0] == '"':
                self.closed = True
                break
            size = 6 if self.pending.startswith("\\u") else 2
            if len(self.pending) < size:
                break
            try:
                decoded = json.loads('"' + self.pending[:size] + '"')
                if 0xD800 <= ord(decoded) <= 0xDBFF:
                    if len(self.pending) < 12:
                        break
                    size = 12
                    decoded = json.loads('"' + self.pending[:size] + '"')
                decoded.encode("utf-8")
            except (ValueError, UnicodeError):
                self.closed = True
                break
            output.append(decoded)
            self.pending = self.pending[size:]
        if output:
            self.visible = True
            self.emit("".join(output))

    def _find_answer(self) -> bool:
        while not self.closed:
            match = (_FIELD if self.checked_change else _CHANGE).match(self.pending)
            if not match or match.end() == len(self.pending):
                self.closed = len(self.pending) > 8192
                return False
            field = match[1] if self.checked_change else "change"
            if field == "answer":
                self.started = self.pending[match.end()] == '"'
                self.closed = not self.started
                self.pending = self.pending[match.end() + 1:]
                return self.started
            if self.checked_change and field not in _REPLY_METADATA:
                self.closed = True
                break
            try:
                value, end = _DECODER.raw_decode(self.pending, match.end())
            except ValueError:
                self.closed = len(self.pending) > 8192
                return False

            if field == "change":
                # A study handoff replaces the node response with a learning plan.
                self.closed = value is not None and (
                    not isinstance(value, dict) or value.get("kind") not in _REPLY_CHANGES
                )
                self.checked_change = True
            elif field == "approach" and self.on_stage and isinstance(value, str) and len(value) <= 180:
                if summary := " ".join(value.split()):
                    self.on_stage("approach:" + summary)
            self.pending = self.pending[end:]
        return False

    def reset(self) -> None:
        if self.visible:
            self.emit(None)
