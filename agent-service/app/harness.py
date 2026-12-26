"""Shared execution, repair and request tracing for the conversational agents."""

from dataclasses import dataclass
from time import monotonic
from typing import Callable, TypeVar
from uuid import UUID, uuid4

from .context_budget import prepare_input
from .prompts import _read
from .provider import LlmProvider, LlmUnavailable, call_model
from .reply_stream import ReplyStream

T = TypeVar("T")


@dataclass(frozen=True)
class Invocation:
    role: str
    prompt_version: str
    model: str
    attempt: int
    elapsed_ms: int
    tokens_in: int
    tokens_out: int
    status: str
    cached_tokens: int | None
    context: dict


class Harness:
    def __init__(self, provider: LlmProvider, request_id: UUID | None = None,
                 on_stage: Callable[[str], None] | None = None, *, node_provider: LlmProvider | None = None,
                 on_preview: Callable[[str | None], None] | None = None,
                 on_reasoning: Callable[[str], None] | None = None):
        self.provider = provider
        self.node_provider = node_provider
        self.request_id = request_id or uuid4()
        self.invocations: list[Invocation] = []
        self.outcome = "failed"
        self.on_stage = on_stage
        self.on_preview = on_preview
        self.on_reasoning = on_reasoning

    def execute_tool(self, stage: str, run: Callable[[], tuple[T, dict]]) -> tuple[T, dict]:
        """Dispatch only a bound read handler. Never replay tools during model repair."""
        if not self.invocations or self.invocations[-1].role != "node" or stage not in {
                "search_library", "read_library", "web_search", "search_notes", "read_notes",
                "search_context", "lookup_prerequisite"}:
            raise PermissionError("Tool outside agent scope")
        if "tool_call" in self.invocations[-1].context:
            raise PermissionError("Tool already dispatched for this model response")
        if self.on_stage:
            self.on_stage(stage)
        start = monotonic()
        try:
            data, trace = run()
        except Exception:
            self.record_tool_result(stage, {"status": "error", "tool": stage})
            raise
        trace = {"tool": stage, "elapsedMs": int((monotonic() - start) * 1000), **trace}
        self.record_tool_result(stage, trace)
        return data, trace

    def record_tool_result(self, stage: str, trace: dict) -> None:
        self.invocations[-1].context["tool_call"] = trace
        if self.on_stage is not None:
            status = trace.get("status")
            status = status if status in ("ok", "empty", "timeout") else "error"
            count = trace.get("resultCount", 0)
            count = min(count, 99999) if type(count) is int and count >= 0 and status == "ok" else 0
            self.on_stage(f"{stage}:{status}:{count}")

    def invoke(self, role: str, version: str, context: dict, parse: Callable[[str], T],
               *, memory_trace: dict | None = None, images: tuple[str, ...] = (),
               provider: LlmProvider | None = None) -> T:
        if self.on_stage is not None:
            self.on_stage(role)
        prompt = _read(version)
        if provider is None:
            provider = self.node_provider if role == "node" and self.node_provider is not None else self.provider
        for attempt in range(2):
            start = monotonic()
            request = context if attempt == 0 else {
                **context, "format_feedback": "上次未通过输出契约。严格按系统要求返回所有必需字段及正确类型。",
            }
            user, breakdown = prepare_input(prompt, request)
            if request.get("learning_preferences"):
                breakdown["learning_preferences_applied"] = True
            if memory_trace:
                breakdown["memory"] = memory_trace
            status = "unavailable"
            completion = None
            stream = getattr(provider, "stream_complete", None)
            preview = None
            if role == "node" and stream and self.on_preview:
                preview = ReplyStream(self.on_preview, self.on_stage)
            model_started = monotonic()

            def forward(delta: str) -> None:
                if delta.strip() and "first_content_ms" not in breakdown:
                    breakdown["first_content_ms"] = int((monotonic() - model_started) * 1000)
                preview.feed(delta)

            try:
                completion = call_model(provider, prompt, user, images=images,
                                        on_delta=forward if preview else None, on_reasoning=self.on_reasoning)
                status = "invalid"
                result = parse(completion.text)
                status = "ok"
                return result
            except ValueError:
                if attempt:
                    raise
            finally:
                if preview and (status != "ok" or not isinstance(getattr(result, "answer", None), str)):
                    preview.reset()
                self.invocations.append(Invocation(
                    role, version, provider.model, attempt, int((monotonic() - start) * 1000),
                    completion.tokens_in if completion else 0, completion.tokens_out if completion else 0, status,
                    completion.cached_tokens if completion else None, breakdown,
                ))
        raise LlmUnavailable("输出契约修复未完成")
