"""供认证后的 Java 网关读写正式提交的教学快照。"""

import hmac
import json
import logging
import os
from queue import SimpleQueue
from threading import Thread
from typing import Annotated, Callable, Literal
from uuid import UUID

from fastapi import APIRouter, Body, Depends, Header, HTTPException, Request, Response
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from . import profile_graph
from .teaching_store import PostgresTeachingStore, TraceWriteError, configured_store
from .contract import TeachingTask
from .dialogue import DialogueRequest, DialogueResult, respond
from .dialogue_memory import MemoryStoreError, prepare_node_memory
from .harness import Harness
from .library import parse_file
from .library_tools import LibrarySession
from .provider import DeepSeekProvider, LlmUnavailable
from .study_workflow import StudyWorkflow, WorkflowError
from .tool_harness import StudyToolHarness
from .web_search import configured_web_search

router = APIRouter(prefix="/internal/teaching")
log = logging.getLogger(__name__)


class Scene(BaseModel):
    explanation: str = Field(min_length=1, max_length=16000)
    task: TeachingTask | None = None


class PlanSnapshot(BaseModel):
    plan: dict


def gateway_owner(
    authorization: Annotated[str | None, Header()] = None,
    x_owner_id: Annotated[UUID | None, Header()] = None,
) -> UUID:
    token = os.environ.get("TEACHING_SCENE_TOKEN")
    if not token or not authorization or not hmac.compare_digest(
            authorization.encode(), f"Bearer {token}".encode()) or x_owner_id is None:
        raise HTTPException(401, "教学网关身份无效")
    return x_owner_id


def request_provider(request: Request) -> DeepSeekProvider:
    key = request.headers.get("x-account-deepseek-key")
    if not key:
        raise HTTPException(403, "请在用户中心保存并启用自己的 DeepSeek API Key 后重试。")
    try:
        owner = UUID(request.headers.get("x-owner-id", ""))
    except ValueError:
        raise HTTPException(401, "教学网关身份无效") from None
    gateway_owner(request.headers.get("authorization"), owner)
    model = request.headers.get("x-account-deepseek-model")
    if model not in {"deepseek-flash", "deepseek-v4-pro"}:
        raise HTTPException(400, "账户模型配置无效")
    return DeepSeekProvider(key, model, "https://api.deepseek.com",
                            float(os.environ.get("LLM_TIMEOUT_SECONDS", "60")))


@router.post("/library/parse")
def parse_library_file(data: Annotated[bytes, Body(media_type="application/octet-stream")],
                       owner: Annotated[UUID, Depends(gateway_owner)],
                       x_library_file_type: Annotated[str, Header()]) -> dict:
    try:
        return parse_file(data, x_library_file_type)
    except ValueError as error:
        raise HTTPException(422, "文件无法解析") from error


def require_store() -> PostgresTeachingStore:
    store = configured_store()
    if store is None:
        raise HTTPException(503, "教学持久层未启用")
    return store


@router.post("/dialogue", response_model=DialogueResult)
def dialogue(req: DialogueRequest, request: Request, owner: Annotated[UUID, Depends(gateway_owner)],
             store: Annotated[PostgresTeachingStore, Depends(require_store)],
             x_study_data_capability: Annotated[str | None, Header()] = None,
             x_prerequisite_capability: Annotated[str | None, Header()] = None,
             x_library_capability: Annotated[str | None, Header()] = None) -> DialogueResult:
    return run_dialogue(req, owner, store, capability=x_study_data_capability,
                        prerequisite_capability=x_prerequisite_capability, library_capability=x_library_capability,
                        model_provider=request_provider(request))


def run_dialogue(req: DialogueRequest, owner: UUID, store: PostgresTeachingStore,
                 on_stage: Callable[[str], None] | None = None, capability: str | None = None,
                 prerequisite_capability: str | None = None,
                 on_preview: Callable[[str | None], None] | None = None,
                 on_reasoning: Callable[[str], None] | None = None,
                 library_capability: str | None = None, model_provider: DeepSeekProvider | None = None) -> DialogueResult:
    harness = None
    try:
        provider = model_provider if model_provider is not None else DeepSeekProvider.from_env()
        settings = req.nodeModel
        node_provider = None
        if settings is not None:
            node_provider = DeepSeekProvider(
                provider.api_key, settings.model, provider.base_url, provider.timeout,
                thinking=settings.thinking, temperature=settings.temperature, reasoning_effort=settings.reasoningEffort,
            )
        harness = Harness(provider, req.requestId, on_stage, node_provider=node_provider, on_preview=on_preview, on_reasoning=on_reasoning)
        if req.profilePool:
            from .profile_recall import select_profile
            req = select_profile(req, harness)
        req = req.model_copy(update={"profileEvidence": profile_graph.related_evidence(
            owner, [item for item in [*req.userMemory, *req.recentStatus] if not item.get("preliminary")])})
        state = None
        state_trace = {}
        state_read_failed = False
        formal = req.studyNode is not None and req.studyNode.phase != "discussion"
        if not formal and req.conversationId and req.nodeScopeId and req.previous and not req.previous.resolved:
            try:
                state = store.read_node_understanding(owner, req.conversationId, req.nodeScopeId)
                if state:
                    state_trace = {"read_version": state.version, "read_message_id": str(state.source_message_id)}
            except (MemoryStoreError, ValueError):
                state_read_failed = True
                state_trace["status"] = "degraded"
        base_url = os.getenv("STUDY_DATA_BASE_URL")
        library = LibrarySession(base_url, library_capability, provider, (node_provider or provider).model, req.text) \
            if base_url and library_capability else None
        note_search = None
        note_read = None
        prerequisite_search = None
        if capability and base_url:
            tools = StudyToolHarness("dialogue_node", capability, base_url, req.timeZone)
            note_search = lambda text: tools.lookup("search_notes", text)
            reader = StudyToolHarness("dialogue_node", capability, base_url, req.timeZone)
            note_read = lambda query: reader.lookup("read_note_pages", query)
        if formal and prerequisite_capability and base_url:
            prerequisites = StudyToolHarness("dialogue_node", prerequisite_capability, base_url)
            prerequisite_search = lambda text: prerequisites.lookup("lookup_prerequisite", text)
        result = respond(req, provider, harness, lambda: prepare_node_memory(store, owner, req, harness),
                         state, note_search, prerequisite_search,
                         web_search=configured_web_search(provider, account_only=model_provider is not None),
                         note_read=note_read, library=library)
        scope = req.requestId if result.resetNode else req.nodeScopeId
        if not formal and result.correction and req.conversationId and scope and req.sourceMessageId and (
            result.resetNode or not state_read_failed
        ):
            version = state.version + 1 if state and not result.resetNode else 1
            try:
                saved = store.save_node_correction(owner, req.conversationId, scope, version,
                                                   req.sourceMessageId, result.correction)
                state_trace["status"] = "saved" if saved else "conflict"
                if saved:
                    state_trace.update(saved_version=version, saved_message_id=str(req.sourceMessageId))
            except MemoryStoreError:
                state_trace["status"] = "degraded"
        if state_trace:
            for call in harness.invocations:
                if call.role == "node":
                    call.context["node_understanding"] = state_trace
        revision = result.discussion.intentRevision if result.discussion else None
        intent_trace = revision.model_dump(mode="json") if revision else None
        if result.studyIntent and result.studyIntent.version:
            intent_trace = {
                "id": str(result.studyIntent.revisionId),
                "version": result.studyIntent.version,
                "source_message_id": str(result.studyIntent.sourceMessageId) if result.studyIntent.sourceMessageId else None,
            }
        if intent_trace:
            for call in harness.invocations:
                if call.role == "node":
                    call.context["intent_revision"] = intent_trace
        updates = {"usage": harness.invocations}
        if library and result.action == "reply":
            updates["libraryReferences"] = list(library.references.values())[:20]
        return result.model_copy(update=updates)
    except (LlmUnavailable, ValueError) as error:
        if harness is not None:
            harness.outcome = "failed"
        raise HTTPException(503, "对话服务暂时不可用") from error
    finally:
        if harness is not None:
            try:
                store.save_dialogue_trace(owner, req.conversationId, harness)
            except TraceWriteError:
                log.warning("对话追踪保存失败，请求 %s", harness.request_id)


@router.post("/dialogue/stream")
def dialogue_stream(req: DialogueRequest, request: Request, owner: Annotated[UUID, Depends(gateway_owner)],
                    store: Annotated[PostgresTeachingStore, Depends(require_store)],
                    x_study_data_capability: Annotated[str | None, Header()] = None,
                    x_prerequisite_capability: Annotated[str | None, Header()] = None,
                    x_library_capability: Annotated[str | None, Header()] = None) -> StreamingResponse:
    provider = request_provider(request)
    events: SimpleQueue[dict | None] = SimpleQueue()

    def produce() -> None:
        try:
            result = run_dialogue(req, owner, store, lambda role: events.put({"stage": role}),
                                  capability=x_study_data_capability, prerequisite_capability=x_prerequisite_capability,
                                  library_capability=x_library_capability, model_provider=provider,
                                  on_reasoning=lambda text: events.put({"reasoning": text}),
                                  on_preview=lambda text: events.put({"reset": True} if text is None else {"delta": text}))
            events.put({"result": result.model_dump(mode="json")})
        except Exception:
            log.warning("对话执行失败，请求 %s", req.requestId)
            events.put({"error": True})
        finally:
            events.put(None)

    def lines():
        Thread(target=produce, daemon=True).start()
        while (event := events.get()) is not None:
            yield json.dumps(event, ensure_ascii=False) + "\n"

    return StreamingResponse(lines(), media_type="application/x-ndjson")


@router.get("/dialogue/traces/{request}")
def dialogue_trace(request: UUID, owner: Annotated[UUID, Depends(gateway_owner)],
                   store: Annotated[PostgresTeachingStore, Depends(require_store)]) -> dict:
    trace = store.read_dialogue_trace(owner, request)
    if trace is None:
        raise HTTPException(404, "对话调用记录不存在")
    return trace


@router.put("/scenes/{conversation}/{session}/{term}", status_code=204)
def save_scene(conversation: UUID, session: UUID, term: UUID, scene: Scene,
               owner: Annotated[UUID, Depends(gateway_owner)],
               store: Annotated[PostgresTeachingStore, Depends(require_store)]) -> Response:
    store.save(owner, conversation, session, term, scene.explanation, scene.task)
    return Response(status_code=204)


@router.get("/scenes/{conversation}/{session}/{term}", response_model=Scene, response_model_exclude_unset=True)
def read_scene(conversation: UUID, session: UUID, term: UUID,
               owner: Annotated[UUID, Depends(gateway_owner)],
               store: Annotated[PostgresTeachingStore, Depends(require_store)]) -> Scene:
    row = store.read(owner, conversation, session, term)
    if row is None:
        raise HTTPException(404, "暂无教学现场")
    return Scene(explanation=row[0], task=row[1])


@router.put("/plans/{conversation}/{session}/{version}", status_code=204)
def save_plan(conversation: UUID, session: UUID, version: UUID, snapshot: PlanSnapshot,
              owner: Annotated[UUID, Depends(gateway_owner)],
              store: Annotated[PostgresTeachingStore, Depends(require_store)]) -> Response:
    if not store.save_plan(owner, conversation, session, version, snapshot.plan):
        raise HTTPException(409, "已采用的计划版本内容不同")
    return Response(status_code=204)


@router.get("/plans/{conversation}/{session}/{version}", response_model=PlanSnapshot)
def read_plan(conversation: UUID, session: UUID, version: UUID,
              owner: Annotated[UUID, Depends(gateway_owner)],
              store: Annotated[PostgresTeachingStore, Depends(require_store)]) -> PlanSnapshot:
    plan = store.read_plan(owner, conversation, session, version)
    if plan is None:
        raise HTTPException(404, "暂无此计划版本")
    return PlanSnapshot(plan=plan)


def workflow(owner: Annotated[UUID, Depends(gateway_owner)],
             store: Annotated[PostgresTeachingStore, Depends(require_store)]) -> StudyWorkflow:
    return StudyWorkflow(store, owner)


Workflow = Annotated[StudyWorkflow, Depends(workflow)]


class Restatement(BaseModel):
    text: str = Field(min_length=1, max_length=5000)
    idempotencyKey: str = Field(min_length=1)
    sessionId: UUID | None = None
    judgeEnabled: bool


class StateChange(BaseModel):
    sessionId: UUID | None = None
    reason: str | None = None


@router.post("/workflow/sessions/start/{target}")
def start_session(target: UUID, flow: Workflow):
    return flow.start(target)


@router.get("/workflow/sessions/{session}")
def get_session(session: UUID, flow: Workflow):
    return flow.get(session)


@router.post("/workflow/sessions/{session}/next")
def advance_session(session: UUID, flow: Workflow):
    return flow.advance(session)


@router.put("/workflow/adoptions/{conversation}/{version}/{session}", status_code=204)
def adopt_plan(conversation: UUID, version: UUID, session: UUID, flow: Workflow):
    flow.adopt(conversation, version, session)
    return Response(status_code=204)


@router.post("/workflow/terms/{term}/restatement")
def restate(term: UUID, request: Restatement, http_request: Request, flow: Workflow):
    provider = (lambda: request_provider(http_request)) if request.judgeEnabled else None
    return flow.restate(term, request.sessionId, request.text, request.idempotencyKey, provider)


@router.post("/workflow/terms/{term}/confirm/{recitation}")
def confirm(term: UUID, recitation: UUID, flow: Workflow):
    return flow.confirm(term, recitation)


@router.post("/workflow/terms/{term}/state/{action}")
def change(term: UUID, action: Literal["self-confirm", "retry", "relearn", "abandon"],
           request: StateChange, flow: Workflow):
    if action == "abandon" and not (request.reason or "").strip():
        raise WorkflowError(400, "REASON_REQUIRED", "放弃必须填写理由")
    return flow.change(term, action, request.sessionId, request.reason)
