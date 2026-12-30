"""General conversation endpoints and shared dialogue execution."""
import logging
import os
from typing import Annotated, Callable
from uuid import UUID

from fastapi import APIRouter, Body, Depends, Header, HTTPException, Request
from fastapi.responses import StreamingResponse

from .model_api import event_stream, gateway_owner, request_provider
from . import profile_graph
from .dialogue_store import DialogueStore, TraceWriteError, configured_dialogue_store
from .dialogue import DialogueRequest, DialogueResult, respond
from .dialogue_memory import MemoryStoreError, prepare_node_memory
from .harness import Harness
from .library import parse_file
from .library_tools import LibrarySession
from .provider import DeepSeekProvider, LlmUnavailable
from .note_reads import NoteReads
from .web_search import configured_web_search

router = APIRouter(prefix="/internal")
log = logging.getLogger(__name__)

def run_dialogue(req: DialogueRequest, owner: UUID, store: DialogueStore | None,
                 on_stage: Callable[[str], None] | None = None, capability: str | None = None,
                 on_preview: Callable[[str | None], None] | None = None,
                 on_reasoning: Callable[[str], None] | None = None,
                 library_capability: str | None = None, model_provider: DeepSeekProvider | None = None,
                 context_capability: str | None = None) -> DialogueResult:
    harness = None
    try:
        provider = model_provider if model_provider is not None else DeepSeekProvider.from_env()
        settings = req.nodeModel
        node_provider = None
        if settings is not None and not getattr(provider, "compatible", False):
            node_provider = DeepSeekProvider(
                provider.api_key, settings.model, provider.base_url, provider.timeout,
                thinking=settings.thinking, temperature=settings.temperature, reasoning_effort=settings.reasoningEffort,
            )
        harness = Harness(provider, req.requestId, on_stage, node_provider=node_provider, on_preview=on_preview, on_reasoning=on_reasoning)
        if req.general and req.memoryScope != "PERSONAL":
            req = req.model_copy(update=dict(profilePool=[], userMemory=[], recentStatus=[], profileEvidence=[],
                                             planningRules=[], situation=[], previous=None, nodeContext=None))
            if req.memoryScope == "CONVERSATION":
                capability = context_capability = None
                req = req.model_copy(update={"personalNotesAvailable": False})
        if req.profilePool:
            from .profile_recall import select_profile
            req = select_profile(req, harness)
        if req.userMemory or req.recentStatus:
            req = req.model_copy(update={"profileEvidence": profile_graph.related_evidence(
                owner, [item for item in [*req.userMemory, *req.recentStatus] if not item.get("preliminary")])})
        state = None
        state_trace = {}
        state_read_failed = False
        if store is not None and req.conversationId and req.nodeScopeId and req.previous and not req.previous.resolved:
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
        if capability and base_url:
            tools = NoteReads(capability, base_url, req.timeZone)
            note_search = lambda text: tools.lookup("search_notes", text)
            reader = NoteReads(capability, base_url, req.timeZone)
            note_read = lambda query: reader.lookup("read_note_pages", query)
        load_memory = None
        if store is not None and req.memoryScope == "PERSONAL":
            load_memory = lambda: prepare_node_memory(store, owner, req, harness)
        result = respond(req, provider, harness, load_memory,
                         state, note_search,
                         web_search=configured_web_search(provider, account_only=model_provider is not None),
                         note_read=note_read, library=library,
                         context_search=(lambda query: query.lookup(owner, context_capability))
                         if req.general and context_capability else None)
        scope = req.requestId if result.resetNode else req.nodeScopeId
        if store is not None and result.correction and req.conversationId and scope and req.sourceMessageId and (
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
        if harness is not None and store is not None:
            try:
                store.save_dialogue_trace(owner, req.conversationId, harness)
            except TraceWriteError:
                log.warning("对话追踪保存失败，请求 %s", harness.request_id)


def stream_dialogue(req, owner, store, provider, x_study_data_capability,
                    x_library_capability, context_capability=None) -> StreamingResponse:
    def run(events):
        result = run_dialogue(req, owner, store, lambda role: events.put({"stage": role}),
                              capability=x_study_data_capability,
                              library_capability=x_library_capability, model_provider=provider,
                              context_capability=context_capability,
                              on_reasoning=lambda text: events.put({"reasoning": text}),
                              on_preview=lambda text: events.put({"reset": True} if text is None else {"delta": text}))
        events.put({"result": result.model_dump(mode="json")})

    return event_stream(run)


def general_request(req: DialogueRequest) -> DialogueRequest:
    if req.studyNode or req.firstLesson or req.learning_preferences:
        raise HTTPException(422, "普通对话不接收教学状态")
    return req.model_copy(update={"general": True})


@router.post("/dialogue")
@router.post("/dialogue/stream")
def general_dialogue(req: DialogueRequest, request: Request, owner: Annotated[UUID, Depends(gateway_owner)],
                     x_study_data_capability: Annotated[str | None, Header()] = None,
                     x_library_capability: Annotated[str | None, Header()] = None):
    provider = request_provider(request)
    req = general_request(req).model_copy(update={"graph_run": request.headers.get("x-graph-run")})
    store = configured_dialogue_store()
    if request.url.path.endswith("/stream"):
        return stream_dialogue(req, owner, store, provider, x_study_data_capability, x_library_capability,
                               request.headers.get("x-workspace-read"))
    return run_dialogue(req, owner, store, capability=x_study_data_capability,
                        library_capability=x_library_capability, model_provider=provider,
                        context_capability=request.headers.get("x-workspace-read"))


@router.post("/library/parse", dependencies=[Depends(gateway_owner)])
def parse_library_file(data: Annotated[bytes, Body(media_type="application/octet-stream")],
                       x_library_file_type: Annotated[str, Header()]) -> dict:
    try:
        return parse_file(data, x_library_file_type)
    except ValueError as error:
        raise HTTPException(422, "文件无法解析") from error


@router.get("/dialogue/traces/{request_id}")
def dialogue_trace(request_id: UUID, owner: Annotated[UUID, Depends(gateway_owner)]) -> dict:
    store = configured_dialogue_store()
    if store is None:
        raise HTTPException(503, "对话存储未启用")
    trace = store.read_dialogue_trace(owner, request_id)
    if trace is None:
        raise HTTPException(404, "对话调用记录不存在")
    return trace
