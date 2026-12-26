"""Shared transport and concurrency limit for capability-scoped reads."""
import os
from dataclasses import dataclass
from math import isfinite
from threading import BoundedSemaphore

import httpx
from pydantic import BaseModel

from .tool_registry import ToolExecutor, ToolRegistry


@dataclass(frozen=True)
class DataContext:
    base_url: str
    capability: str
    time_zone: str = "UTC"


def data_query(path):
    def query(context, arguments, timeout):
        payload = arguments.model_dump(mode="json", exclude_none=True)
        if path == "notes" and "range" in payload:
            payload["range"]["timeZone"] = context.time_zone
        response = httpx.post(f"{context.base_url}/internal/study-data/{path}",
                              json=payload,
                              headers={"X-Study-Data-Capability": context.capability},
                              timeout=timeout)
        response.raise_for_status()
        return response.json()

    return query


_slots = BoundedSemaphore(8)


def tool_timeout():
    try:
        seconds = float(os.getenv("STUDY_TOOL_TIMEOUT_MS", "4000")) / 1000
    except ValueError:
        return 4.0
    return max(0.001, seconds) if isfinite(seconds) else 4.0


class ReadTools:
    def __init__(self, registry: ToolRegistry, role, capability, base_url, time_zone="UTC"):
        self._executor = ToolExecutor(
            registry, role, DataContext(base_url.rstrip("/"), capability, time_zone),
            max_calls=1, timeout=tool_timeout(), slots=_slots,
        )

    def lookup(self, tool, text):
        arguments = text.model_dump() if isinstance(text, BaseModel) else {"text": text}
        return self._executor.execute(tool, arguments)
