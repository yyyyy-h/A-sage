"""模型供应商适配。

约定：这一层只负责"发两段文本、收回一段文本"，不做任何业务判断。
"""

from __future__ import annotations

import json
import os
from dataclasses import dataclass
from typing import Callable, Protocol

import httpx

from .agent_loop import io_timeout, reserve_retry, model_start


@dataclass(frozen=True)
class Completion:
    text: str
    tokens_in: int = 0
    tokens_out: int = 0
    cached_tokens: int | None = None


class LlmProvider(Protocol):
    model: str

    def complete(self, system: str, user: str) -> Completion: ...


class LlmUnavailable(RuntimeError):
    """网络/鉴权/限流等不可用情况。上层据此返回 unavailable。"""


class InterruptedStream(LlmUnavailable):
    """The upstream connection closed before the final event."""


def transient(error: Exception) -> bool:
    cause = error.__cause__ or error
    if isinstance(cause, httpx.HTTPStatusError):
        return cause.response.status_code in (502, 503, 504)
    return isinstance(cause, (httpx.TransportError, InterruptedStream))


class DeepSeekProvider:
    """DeepSeek（OpenAI 兼容接口）。不引厂商 SDK。"""

    def __init__(
        self,
        api_key: str,
        model: str = "deepseek-flash",
        base_url: str = "https://api.deepseek.com",
        timeout: float = 60.0,
        *,
        thinking: bool | None = None,
        temperature: float | None = None,
        reasoning_effort: str | None = None,
        compatible: bool = False,
    ) -> None:
        self.api_key = api_key
        self.compatible = compatible
        self.model = model
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.thinking = thinking
        self.temperature = temperature
        self.reasoning_effort = reasoning_effort

    @classmethod
    def from_env(cls) -> "DeepSeekProvider":
        key = os.environ.get("LLM_API_KEY", "").strip()
        if not key:
            raise LlmUnavailable("LLM_API_KEY 未配置")
        return cls(
            api_key=key,
            model=os.environ.get("LLM_MODEL", "deepseek-flash"),
            base_url=os.environ.get("LLM_BASE_URL", "https://api.deepseek.com"),
            timeout=float(os.environ.get("LLM_TIMEOUT_SECONDS", "60")),
        )

    def _payload(self, system: str, user: str, *, stream: bool, images: tuple[str, ...] = ()) -> dict:
        content = user
        if images:
            content = [{"type": "text", "text": user}, *(
                {"type": "image_url", "image_url": {"url": image}} for image in images)]
        payload = {
            "model": self.model,
            "messages": [
                {"role": "system", "content": system},
                {"role": "user", "content": content},
            ],
            "stream": stream,
        }
        if self.compatible:
            if self.reasoning_effort:
                payload["reasoning_effort"] = self.reasoning_effort
        elif self.thinking is None:
            payload["temperature"] = 0
        else:
            payload["thinking"] = {"type": "enabled" if self.thinking else "disabled"}
            if self.thinking and self.reasoning_effort is not None:
                payload["reasoning_effort"] = self.reasoning_effort
            if not self.thinking and self.temperature is not None:
                payload["temperature"] = self.temperature
        return payload

    def _headers(self) -> dict:
        return {"Authorization": f"Bearer {self.api_key}", "Content-Type": "application/json"}

    def complete(self, system: str, user: str, *, images: tuple[str, ...] = ()) -> Completion:
        try:
            response = httpx.post(
                f"{self.base_url}/chat/completions",
                headers=self._headers(),
                json=self._payload(system, user, stream=False, images=images),
                timeout=io_timeout(self.timeout),
            )
            response.raise_for_status()
            body = response.json()
        except Exception as exc:  # noqa: BLE001 - 任何异常都视为不可用
            raise LlmUnavailable(f"LLM 调用失败: {exc}") from exc

        return self._completion(body.get("choices", [{}])[0].get("message", {}).get("content", ""),
                                body.get("usage") or {})

    def stream_complete(self, system: str, user: str, on_delta: Callable[[str], None],
                        *, on_reasoning: Callable[[str], None] | None = None, images: tuple[str, ...] = ()) -> Completion:
        payload = self._payload(system, user, stream=True, images=images)
        payload["stream_options"] = {"include_usage": True}
        chunks = []
        usage = {}
        try:
            with httpx.stream("POST", f"{self.base_url}/chat/completions", headers=self._headers(),
                              json=payload, timeout=io_timeout(self.timeout)) as response:
                response.raise_for_status()
                for line in response.iter_lines():
                    io_timeout(self.timeout)
                    if not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if data == "[DONE]":
                        return self._completion("".join(chunks), usage)
                    event = json.loads(data)
                    if event.get("error"):
                        raise LlmUnavailable("模型流式响应失败")
                    usage = event.get("usage") or usage
                    choices = event.get("choices") or []
                    if choices and (choices[0].get("finish_reason") in ("length", "content_filter", "tool_calls")
                                    or choices[0].get("delta", {}).get("tool_calls")):
                        raise LlmUnavailable("模型输出不完整或工具格式不受支持")
                    if choices and on_reasoning:
                        reasoning = choices[0].get("delta", {}).get("reasoning_content")
                        if isinstance(reasoning, str) and reasoning:
                            on_reasoning(reasoning)
                    if choices and (text := choices[0].get("delta", {}).get("content")):
                        chunks.append(text)
                        on_delta(text)
        except (httpx.HTTPError, ValueError) as exc:
            raise LlmUnavailable("模型流式响应读取失败") from exc
        raise InterruptedStream("模型流式响应提前结束")

    @staticmethod
    def _completion(text: str, usage: dict) -> Completion:
        if not text.strip():
            raise LlmUnavailable("模型返回为空")
        return Completion(
            text=text,
            tokens_in=int(usage.get("prompt_tokens", 0)),
            tokens_out=int(usage.get("completion_tokens", 0)),
            cached_tokens=usage.get("prompt_cache_hit_tokens", (usage.get("prompt_tokens_details") or {}).get("cached_tokens")),
        )


def call_model(provider: LlmProvider, system: str, user: str, *,
               images: tuple[str, ...] = (), on_delta: Callable[[str], None] | None = None,
               on_reasoning: Callable[[str], None] | None = None,
               buffered: bool = False,
               reset_private: Callable[[], bool] | None = None) -> Completion:
    """Retry a transport failure only while output is private or still empty."""
    delivered = False

    def track(send):
        def forward(fragment):
            nonlocal delivered
            delivered = True
            send(fragment)
        return forward if send else None

    def attempt():
        return _call_once(provider, system, user, images=images,
                          on_delta=track(on_delta), on_reasoning=track(on_reasoning))

    model_start()
    while True:
        try:
            return attempt()
        except LlmUnavailable as error:
            if not transient(error):
                raise
            if delivered and not buffered and not (reset_private and reset_private()):
                raise
            if not reserve_retry():
                raise


def _call_once(provider: LlmProvider, system: str, user: str, *,
               images: tuple[str, ...] = (), on_delta: Callable[[str], None] | None = None,
               on_reasoning: Callable[[str], None] | None = None) -> Completion:
    """One model attempt. Only the output validator may request a repair."""
    options = {"images": images} if images else {}
    if on_delta is None:
        return provider.complete(system, user, **options)
    stream = getattr(provider, "stream_complete", None)
    if stream is None:
        result = provider.complete(system, user, **options)
        on_delta(result.text)
        return result
    if on_reasoning is not None:
        options["on_reasoning"] = on_reasoning
    return stream(system, user, on_delta, **options)
