import os
from typing import Literal

import httpx

from .agent_loop import io_timeout
from .provider import transient
from pydantic import BaseModel, ConfigDict, Field


class ContextSearch(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    source: Literal["memory", "notes", "history", "long_term", "recent", "contrast", "overview"]
    text: str = Field(min_length=2, max_length=100)

    def lookup(self, owner, capability):
        rows = []
        retryable = False
        try:
            response = httpx.post(os.environ["STUDY_DATA_BASE_URL"].rstrip("/") + "/internal/workspace/context",
                                  json=self.model_dump(), timeout=io_timeout(5),
                                  headers={"X-Owner-Id": str(owner), "X-Workspace-Read": capability})
            response.raise_for_status()
            data = response.json()
            if not isinstance(data, list) or len(data) > 6 or not all(isinstance(row, dict) for row in data):
                raise ValueError()
            rows = data
            status = "ok" if rows else "empty"
        except httpx.TimeoutException:
            status = "timeout"
            retryable = True
        except (httpx.HTTPError, KeyError, TypeError, ValueError) as exc:
            retryable = transient(exc)
            status = "error"
        return rows, {**({"retryable": True} if retryable else {}), "status": status, "resultCount": len(rows), "used": bool(rows)}
