"""供认证后的 Java 网关读写正式提交的教学快照。"""

import os
from functools import partial
from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, Body, Depends, Header, HTTPException, Request, Response
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from .contract import TeachingTask
from .dialogue import DialogueRequest, DialogueResult
from .model_api import gateway_owner, request_provider
from .dialogue_api import run_dialogue, stream_dialogue
from .library import parse_file
from .tool_harness import StudyToolHarness
from .study_workflow import StudyWorkflow, WorkflowError
from .teaching_store import PostgresTeachingStore, configured_store

router = APIRouter(prefix="/internal/teaching")


class Scene(BaseModel):
    explanation: str = Field(min_length=1, max_length=16000)
    task: TeachingTask | None = None


class PlanSnapshot(BaseModel):
    plan: dict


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


def prerequisite_reader(capability: str | None):
    base_url = os.getenv("STUDY_DATA_BASE_URL")
    if not capability or not base_url:
        return None
    tools = StudyToolHarness("dialogue_node", capability, base_url)
    return partial(tools.lookup, "lookup_prerequisite")


@router.post("/dialogue", response_model=DialogueResult)
def dialogue(req: DialogueRequest, request: Request, owner: Annotated[UUID, Depends(gateway_owner)],
             store: Annotated[PostgresTeachingStore, Depends(require_store)],
             x_study_data_capability: Annotated[str | None, Header()] = None,
             x_prerequisite_capability: Annotated[str | None, Header()] = None,
             x_library_capability: Annotated[str | None, Header()] = None) -> DialogueResult:
    return run_dialogue(req, owner, store, capability=x_study_data_capability,
                        prerequisite_search=prerequisite_reader(x_prerequisite_capability),
                        library_capability=x_library_capability,
                        model_provider=request_provider(request))


@router.post("/dialogue/stream")
def dialogue_stream(req: DialogueRequest, request: Request, owner: Annotated[UUID, Depends(gateway_owner)],
                    store: Annotated[PostgresTeachingStore, Depends(require_store)],
                    x_study_data_capability: Annotated[str | None, Header()] = None,
                    x_prerequisite_capability: Annotated[str | None, Header()] = None,
                    x_library_capability: Annotated[str | None, Header()] = None) -> StreamingResponse:
    return stream_dialogue(req, owner, store, request_provider(request), x_study_data_capability,
                           prerequisite_reader(x_prerequisite_capability), x_library_capability)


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
