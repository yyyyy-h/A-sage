"""One turn. Only bounded, read-only actions may feed back into the model."""
from dataclasses import dataclass
from time import monotonic
from typing import Callable, Generic, TypeVar

T = TypeVar("T")


@dataclass(frozen=True)
class Read:
    key: str
    execute: Callable[[], None]


@dataclass(frozen=True)
class Finish(Generic[T]):
    value: T


def run_loop(decide: Callable[[int], Read | Finish[T]], stop: Callable[[str], T],
             *, max_reads: int, seconds: float = 150) -> T:
    """Reserve a final model decision after the last observation. Never replay a read."""
    deadline = monotonic() + seconds
    def finalize(reason):
        result = stop(reason)
        return stop("timeout") if monotonic() >= deadline else result

    seen = set()
    for remaining in range(max_reads, -1, -1):
        if monotonic() >= deadline:
            return stop("timeout")
        decision = decide(remaining)
        if monotonic() >= deadline:
            return stop("timeout")
        if isinstance(decision, Finish):
            return decision.value
        if not remaining:
            return finalize("limit")
        if decision.key in seen:
            return finalize("duplicate")
        seen.add(decision.key)
        decision.execute()
    raise AssertionError("unreachable")
