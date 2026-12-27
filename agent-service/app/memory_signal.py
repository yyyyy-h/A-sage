"""Shared comparison rules for validated observations from one source revision."""
from collections.abc import Callable
import json
from pathlib import Path
import re
from typing import Literal, TypeVar

MemoryKind = Literal["preference", "constraint", "interest", "tendency", "recent"]
T = TypeVar("T")


def comparison_key(text: str) -> str:
    # Mirrors ContextBuilder.comparisonKey. Keep original content and quotes for display.
    return " ".join(text.split()).lower().rstrip("。").rstrip()


_rules_path = Path(__file__).resolve().parents[2] / "contracts" / "memory-equivalence.json"
_rules = [(row["kind"], re.compile(row["pattern"]), row["replacement"])
          for row in json.loads(_rules_path.read_text(encoding="utf-8"))]


def semantic_key(kind: MemoryKind, content: str) -> str:
    text = comparison_key(content)
    for scope, pattern, replacement in _rules:
        if scope in ("*", kind) and (match := pattern.fullmatch(text)):
            text = re.sub(r"\$(\d+)", lambda m: match[int(m[1])], replacement)
    return text


def distinct_signals(signals: list[T], key: Callable[[T], tuple],
                     priority: Callable[[T], tuple]) -> list[T]:
    """Resolve equivalent observations without combining unrelated revision targets."""
    selected = {}
    for signal in signals:
        identity = key(signal)
        if identity not in selected or priority(signal) > priority(selected[identity]):
            selected[identity] = signal
    return list(selected.values())
