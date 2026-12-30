"""Authenticated model transport. Workspace reads require a separate turn capability."""
import hmac
import json
import logging
import os
from queue import SimpleQueue
from threading import Thread
from typing import Annotated, Callable
from uuid import UUID

from fastapi import APIRouter, Depends, Header, HTTPException, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, ConfigDict, Field

from .workspace_loop import run_workspace
from .prompts import render_system
from .context_budget import prepare_gateway_input
from .provider import DeepSeekProvider, LlmUnavailable, call_model

router = APIRouter(prefix="/internal/model")
log = logging.getLogger(__name__)


def gateway_owner(
    authorization: Annotated[str | None, Header()] = None,
    x_owner_id: Annotated[UUID | None, Header()] = None,
) -> UUID:
    token = os.environ.get("TEACHING_SCENE_TOKEN")
    if not token or not authorization or not hmac.compare_digest(
            authorization.encode(), f"Bearer {token}".encode()) or x_owner_id is None:
        raise HTTPException(401, "对话网关身份无效")
    return x_owner_id


def request_provider(request: Request) -> DeepSeekProvider:
    key = request.headers.get("x-account-deepseek-key")
    if not key:
        raise HTTPException(403, "请在用户中心保存并启用自己的 API Key 后重试。")
    try:
        owner = UUID(request.headers.get("x-owner-id", ""))
    except ValueError:
        raise HTTPException(401, "对话网关身份无效") from None
    gateway_owner(request.headers.get("authorization"), owner)
    model = request.headers.get("x-account-deepseek-model")
    endpoint = request.headers.get("x-account-base-url")
    if endpoint and model:
        effort = request.headers.get("x-account-effort")
        if (endpoint in {"http://host.docker.internal:8317/v1", "http://127.0.0.1:8317/v1"}
                and model == "gpt-6.3-astra" and effort == "light"):
            effort = "low"  # Compatibility for the original CPA preset.
        return DeepSeekProvider(key, model, endpoint, float(os.environ.get("LLM_TIMEOUT_SECONDS", "60")),
                                compatible=True, reasoning_effort=effort)
    if model not in {"deepseek-flash", "deepseek-v4-pro"}:
        raise HTTPException(400, "账户模型配置无效")
    return DeepSeekProvider(key, model, "https://api.deepseek.com",
                            float(os.environ.get("LLM_TIMEOUT_SECONDS", "60")))


def event_stream(run: Callable[[SimpleQueue], None]) -> StreamingResponse:
    events: SimpleQueue[dict | None] = SimpleQueue()

    def produce() -> None:
        try:
            run(events)
        except Exception as exc:
            # Record location only. Provider exceptions may contain credentials or prompts.
            cause = exc.__cause__ or exc
            trace = cause.__traceback__
            while trace and trace.tb_next:
                trace = trace.tb_next
            log.warning("Agent stream failed type=%s cause=%s location=%s:%s",
                        type(exc).__name__, type(cause).__name__,
                        trace.tb_frame.f_code.co_name if trace else "-", trace.tb_lineno if trace else 0)
            events.put({"error": True})
        finally:
            events.put(None)

    def lines():
        Thread(target=produce, daemon=True).start()
        while (event := events.get()) is not None:
            yield json.dumps(event, ensure_ascii=False) + "\n"

    return StreamingResponse(lines(), media_type="application/x-ndjson")


class ModelRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    system: str = Field(max_length=200_000)
    user: str = Field(max_length=2_000_000)
    stream: bool = False
    workspace: bool = False


@router.post("/complete", dependencies=[Depends(gateway_owner)])
def complete(body: ModelRequest, request: Request):
    provider = request_provider(request)
    body = body.model_copy(update={"system": render_system(body.system)})

    try:
        user, usage = prepare_gateway_input(body.system, body.user, workspace=body.workspace)
    except ValueError:
        raise HTTPException(413, "必要资料超过上下文预算，请缩小范围") from None

    def invoke(delta=None):
        result = call_model(provider, body.system, user, on_delta=delta)
        return {"model": provider.model, "tokensIn": result.tokens_in, "tokensOut": result.tokens_out,
                **({"text": result.text} if delta is None else {"context": usage} if usage else {})}

    if not body.stream:
        try:
            return invoke()
        except LlmUnavailable:
            raise HTTPException(503, "模型暂不可用") from None

    capability = request.headers.get("x-workspace-read")
    owner = request.headers.get("x-owner-id")

    def run(events):
        if body.workspace:
            # A missing grant narrows capabilities, never bypasses the shared runtime.
            context = json.loads(body.user)
            if not isinstance(context, dict):
                raise ValueError("Invalid workspace input")
            grant = None if context.get("memoryScope") == "CONVERSATION" else capability
            run_workspace(provider, body.system, context, events, owner, grant,
                          request.headers.get("x-workspace-write") if grant else None,
                          graph_run=request.headers.get("x-graph-run"))
            return
        result = invoke(lambda text: events.put({"delta": text}))
        events.put({"result": result})

    return event_stream(run)
