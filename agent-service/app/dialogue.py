"""Run the node agent and hand off explicit learning-plan requests."""

from typing import Annotated, Literal
from datetime import date, datetime, timedelta, timezone
import re
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field

from .contract import (DeclaredTerm, LearningIntent, LearningPreferences, MechanismStep, NodeCorrection, NodeUnderstanding, PreferenceSignal,
                       RecentTurn, ReturnPoint, TeachingTask)
from .context_search import ContextSearch
from .verification import Clarification, finish_after_reads, verification
from .agent_loop import Finish, Read, run_loop, pause_summary
from .harness import Harness, Invocation
from .provider import LlmProvider
from .prompts import GENERAL_VERSION, NODE_VERSION
from .model_output import extract_json
from .note_reads import NoteData, NoteQuery, NoteReadQuery
from .web_search import WebQuery, WebReference

PlanStep = Annotated[str, Field(min_length=1, max_length=200, pattern=r"\S")]


class IntentRevision(BaseModel):
    id: UUID
    version: int = Field(ge=1)
    parent_id: UUID | None = None
    source_message_id: UUID | None = None
    reason: Literal["opened", "intent", "tension", "core_confusion", "new_topic"]


class Discussion(BaseModel):
    originalQuestion: str = Field(min_length=1, max_length=2000)
    situation: str = Field(max_length=300)
    tension: str = Field(max_length=300)
    outcome: str = Field(max_length=300)
    intent: str = Field(default="", max_length=300)
    confusion: str = Field(default="", max_length=300)
    evidence: str = Field(default="", max_length=200)
    steps: list[PlanStep] = Field(default_factory=list, max_length=4)
    focus: str = Field(default="", max_length=400)
    intentRevision: IntentRevision | None = None
    # A completed discussion stays in history but no longer supplies the active frame.
    resolved: bool = False


class NodeContext(BaseModel):
    confusion: str = Field(default="", max_length=300)
    explanationTried: str = Field(default="", max_length=300)


class DialogueTurn(RecentTurn):
    text: str = Field(min_length=1)
    id: UUID | None = None


class StudyNodeFacts(BaseModel):
    name: str = Field(min_length=1, max_length=200)
    phase: str
    definition: str | None = None
    explanation: str | None = None
    task: TeachingTask | None = None
    understanding: NodeUnderstanding | None = None
    returnPoint: ReturnPoint | None = None
    mechanismSteps: list[MechanismStep] = Field(default_factory=list, max_length=6)
    newTermsRemaining: int = 0
    previousLessonAvailable: bool = False
    canDraftCurrent: bool = False


class NodeModelSettings(BaseModel):
    model: Literal["deepseek-flash", "deepseek-v4-pro"]
    thinking: bool
    temperature: float | None = Field(default=None, ge=0, le=2)
    reasoningEffort: Literal["low", "high", "max"] | None = None


class FirstLesson(BaseModel):
    anchors: list[dict[str, str]] = Field(default_factory=list, max_length=32)
    forbiddenTerms: list[str] = Field(default_factory=list, max_length=200)
    revisionFeedback: str | None = Field(default=None, max_length=2000)


class DialogueRequest(BaseModel):
    graph_run: str | None = Field(default=None, exclude=True, repr=False)
    general: bool = Field(default=False, exclude=True)
    text: str = Field(min_length=1, max_length=5000)
    recent: list[DialogueTurn | RecentTurn] = Field(default_factory=list)
    previous: Discussion | None = None
    nodeContext: NodeContext | None = None
    requestId: UUID | None = None
    conversationId: UUID | None = None
    topicId: UUID | None = None
    nodeScopeId: UUID | None = None
    sourceMessageId: UUID | None = None
    learning_preferences: LearningPreferences | None = None
    studyNode: StudyNodeFacts | None = None
    localDate: date | None = None
    timeZone: str = "UTC"
    nodeModel: NodeModelSettings | None = None
    planningRules: list[Annotated[str, Field(max_length=180)]] = Field(default_factory=list, max_length=30)
    situation: list[dict] = Field(default_factory=list, max_length=8)
    profilePool: list[dict] = Field(default_factory=list)
    profileCoverage: dict[str, str] = Field(default_factory=dict, max_length=7)
    userMemory: list[dict] = Field(default_factory=list, max_length=80)
    recentStatus: list[dict] = Field(default_factory=list, max_length=16)
    profileEvidence: list[list[dict]] = Field(default_factory=list, exclude=True)
    memoryScope: Literal["CONVERSATION", "ON_DEMAND", "PERSONAL"] = "PERSONAL"
    personalNotesAvailable: bool = False
    firstLesson: FirstLesson | None = None
    libraryAttached: bool = False
    libraryAttachmentPreview: bool = True


class PlanChange(BaseModel):
    kind: Literal["intent", "tension", "core_confusion", "progress", "new_topic", "study"]
    evidence: str = Field(min_length=2, max_length=200)
    impact: str = Field(min_length=1, max_length=300)
    goal: str | None = Field(default=None, min_length=1, max_length=200, pattern=r"\S")


class ConversationReply(BaseModel):
    answer: str = Field(min_length=1, max_length=12000, pattern=r"\S")
    approach: str | None = Field(default=None, max_length=180)
    change: PlanChange | None = None
    correction: NodeCorrection | None = None
    memoryNoteIds: list[UUID] = Field(default_factory=list, max_length=3)


class NodeReply(ConversationReply):
    local: NodeContext = Field(default_factory=NodeContext)
    preferenceSignal: PreferenceSignal | None = None
    newTerms: list[PlanStep] = Field(default_factory=list, max_length=5)
    resumeEvidence: str | None = Field(default=None, max_length=120)
    declaredTerms: list[DeclaredTerm] = Field(default_factory=list, max_length=2)


class NoteLookup(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    searchNotes: Annotated[str, Field(min_length=1, max_length=200)] | NoteQuery


class NoteReadLookup(BaseModel):
    model_config = ConfigDict(extra="forbid")
    readNotes: NoteReadQuery


class PrerequisiteLookup(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    lookupPrerequisite: str = Field(min_length=1, max_length=100)
    evidence: str = Field(min_length=2, max_length=200)


class StudyAction(BaseModel):
    model_config = ConfigDict(extra="forbid")
    studyAction: Literal["note_current", "note_previous", "note_conversation", "teach", "recite", "confirm", "advance", "retry"]
    evidence: str = Field(min_length=1, max_length=200)
    notebookName: str | None = Field(default=None, min_length=1, max_length=60, pattern=r"\S")


class WebLookup(BaseModel):
    model_config = ConfigDict(extra="forbid")
    web_search: WebQuery


class DialogueResult(BaseModel):
    action: Literal["reply", "study", "workflow"]
    answer: str | None = None
    approach: str | None = None
    goal: str | None = None
    studyIntent: LearningIntent | None = None
    discussion: Discussion | None = None
    nodeContext: NodeContext | None = None
    correction: NodeCorrection | None = None
    preferenceSignal: PreferenceSignal | None = None
    resetNode: bool = False
    usage: list[Invocation] = Field(default_factory=list)
    materialReferences: list[dict[str, str]] = Field(default_factory=list)
    webReferences: list[WebReference] = Field(default_factory=list)
    libraryReferences: list[dict] = Field(default_factory=list)
    toolTrace: dict | None = None
    studyAction: str | None = None
    notebookName: str | None = None
    newTerms: list[str] = Field(default_factory=list)
    resumeEvidence: str | None = None
    expandedPrerequisite: str | None = None
    declaredTerms: list[DeclaredTerm] | None = None


def _revision(harness: Harness, request: DialogueRequest, evidence: str, reason,
              prior: IntentRevision | None = None) -> IntentRevision:
    source = request.sourceMessageId if evidence in request.text else next(
        (turn.id for turn in reversed(request.recent)
         if isinstance(turn, DialogueTurn) and turn.id and turn.role == "you" and evidence in turn.text),
        None,
    )
    return IntentRevision(id=harness.request_id, parent_id=prior.id if prior else None,
                          version=prior.version + 1 if prior else 1, reason=reason, source_message_id=source)


def _revise_frame(harness: Harness, request: DialogueRequest, frame: Discussion,
                  change: PlanChange) -> Discussion:
    evidence = change.evidence.strip()
    focus = change.impact.strip()
    if change.kind == "new_topic":
        return Discussion(originalQuestion=request.text[:2000], situation="", tension="", outcome="",
                          focus=focus, evidence=evidence,
                          intentRevision=_revision(harness, request, evidence, "new_topic"))

    field = {"intent": "intent", "tension": "tension", "core_confusion": "confusion"}.get(change.kind)
    updates = {"focus": focus, "steps": []}
    if field and evidence != getattr(frame, field):
        updates.update({field: evidence, "evidence": evidence,
                        "intentRevision": _revision(harness, request, evidence, change.kind, frame.intentRevision)})
    return frame.model_copy(update=updates)


def _node(harness: Harness, request: DialogueRequest, frame: Discussion, focus: str,
          local: NodeContext | None, memory=None,
          understanding: NodeUnderstanding | None = None, note_search=None, prerequisite_search=None,
          web_search=None, note_read=None, library=None, context_search=None):
    recent, recalled, memory_trace = memory if memory else (
        [turn.model_dump(exclude={"id"}) for turn in request.recent], [], {})
    context = {"text": request.text, "discussion": frame.model_dump(mode="json"),
               "recent": [{key: turn[key] for key in ("role", "text")} for turn in recent],
               "local": local.model_dump() if local else None,
               "task": {"action": "answer", "focus": focus},
               "can_search_web": web_search is not None}
    if request.general:
        context.pop("local")
        context["memoryScope"] = request.memoryScope
        if request.memoryScope == "PERSONAL" and request.profileCoverage:
            context["profileCoverage"] = request.profileCoverage
        context["can_search_context"] = context_search is not None
        if context_search is not None:
            context["memory_lookup"] = {
                "policy": "初始材料只是一小部分。用户询问本人习惯、经历、近期表现或评价自身行为时，"
                          "判断具体执行情况时，若只有计划、习惯或相邻日期记录，先查 recent，按日期和事项核对实际结果。若缺依据，先调用对应检索，再回答。未查不能说没有记录。"
                          "评价绝对化自我判断前，如尚无反例或适用条件，先查相反选择。"
                          "知识问题不调用。已有足够信息或已检索过同一主题时直接答复。",
                "sources": {"long_term": "本人画像和长期习惯", "recent": "近期状态和执行记录",
                            "contrast": "本人选择、反例及适用条件"},
                "format": {"searchContext": {"source": "long_term", "text": "行为习惯"}},
            }
        context["can_search_notes"] = note_search is not None
    if recalled:
        context["recalled"] = recalled
    if understanding:
        context["confirmed_understanding"] = understanding.model_dump(mode="json")
    if request.learning_preferences:
        context["learning_preferences"] = request.learning_preferences.model_dump(exclude_defaults=True)
    for key, items in (("user_memory", request.userMemory), ("recent_status", request.recentStatus)):
        if items:
            context[key] = [{field: value for field, value in item.items()
                             if field not in {"messageId", "sourceVersion"}}
                            for item in items]
    if request.general:
        if request.localDate:
            context["today"] = request.localDate.isoformat()
            context["time_zone"] = request.timeZone
        for key in ("user_memory", "recent_status"):
            for index, item in enumerate(context.get(key, []), start=1):
                item["observationId"] = f"{key}-{index}"
    if request.general and request.planningRules:
        context["planningRules"] = request.planningRules
    if request.general and request.situation:
        context["situation"] = request.situation
    if request.general and request.recentStatus:
        context["recent_status"] = [{**row, "sourceType": "dialogue" if src.get("messageId") else "record"}
                                    for row, src in zip(context["recent_status"], request.recentStatus)]
    if request.profileEvidence:
        context["related_profile_evidence"] = {
            "instruction": "这些是有多条现行依据的画像线索。只在和当前任务相关时使用。日期和适用范围仍以原条目为准。",
            "groups": request.profileEvidence,
        }

    if note_search:
        context["can_search_notes"] = True
        if request.personalNotesAvailable:
            context["can_search_personal_notes"] = True
        today = request.localDate or datetime.now(timezone.utc).date()
        week_start = today - timedelta(days=today.weekday())
        context["note_search_calendar"] = {
            "today": today.isoformat(), "tomorrow": (today + timedelta(days=1)).isoformat(),
            "yesterday": (today - timedelta(days=1)).isoformat(),
            "this_week_start": week_start.isoformat(), "last_week_start": (week_start - timedelta(days=7)).isoformat(),
            "recent_start": (today - timedelta(days=6)).isoformat(),
            "time_zone": request.timeZone,
        }
    can_draft_conversation = bool(request.conversationId and request.sourceMessageId
                                  and any(turn.role == "agent" for turn in request.recent))
    if can_draft_conversation:
        context["can_draft_conversation"] = True
    study_node = request.studyNode
    if study_node:
        context["study_node"] = study_node.model_dump(mode="json", exclude_none=True, exclude={"understanding"})
        if study_node.understanding:
            context["confirmed_understanding"] = study_node.understanding.model_dump(mode="json")
        if prerequisite_search:
            context["can_lookup_prerequisite"] = True
    if request.firstLesson is not None:
        context["first_lesson"] = request.firstLesson.model_dump(exclude_none=True)
        context["task"]["action"] = "first_lesson"
        context["can_draft_conversation"] = False
    if library:
        context["can_use_library"] = True
        context["library_tools"] = {
            "search": {"searchLibrary": {"text": "文件名或正文关键词"}},
            "read": {"readLibrary": {"fileId": "检索或附件返回的 ID", "page": 1, "count": 1, "view": "text"}},
        }
        if request.libraryAttached:
            if harness.on_stage:
                harness.on_stage("read_library")
            context["library_attachments"] = library.attachments(request.libraryAttachmentPreview)

    def parse(raw, allow_lookup=False, allow_read=False):
        # Some providers emit real line breaks inside the Markdown answer string.
        payload = extract_json(raw, strict=False)
        if request.general and isinstance(payload, dict) and "askUser" in payload:
            if len(payload) != 1:
                raise ValueError("Clarification must stand alone")
            return ConversationReply(answer=Clarification.model_validate(payload["askUser"]).render())
        if isinstance(payload, dict) and "searchContext" in payload:
            if len(payload) != 1 or not context.get("can_search_context"):
                raise ValueError("Context search unavailable")
            return ContextSearch.model_validate(payload["searchContext"])
        if isinstance(payload, dict) and ("searchLibrary" in payload or "readLibrary" in payload):
            from .library_tools import LibraryRead, LibrarySearch

            if library is None or not library.remaining or len(payload) != 1:
                raise ValueError("Library tools unavailable")
            if "searchLibrary" in payload:
                return LibrarySearch.model_validate(payload["searchLibrary"])
            return LibraryRead.model_validate(payload["readLibrary"])
        if isinstance(payload, dict) and "readNotes" in payload:
            if not allow_read:
                raise ValueError("Note pages are unavailable")
            return NoteReadLookup.model_validate(payload)
        if isinstance(payload, dict) and "studyAction" in payload:
            if not allow_lookup or request.firstLesson is not None or trace is not None:
                raise ValueError("Study action is unavailable")
            action = StudyAction.model_validate(payload)
            evidence = action.evidence.strip()
            if not evidence or evidence not in request.text:
                raise ValueError("Study action needs user evidence")
            if action.notebookName is not None and (
                action.studyAction not in ("note_current", "note_previous", "note_conversation")
                or action.notebookName not in request.text
            ):
                raise ValueError("Notebook destination must be named by the learner")
            if action.studyAction == "note_conversation" and can_draft_conversation:
                return action
            if not study_node:
                raise ValueError("Study action is unavailable")
            phases = {"teach": "queued", "recite": "explained", "confirm": "judging",
                      "advance": "confirmed", "retry": "blocked"}
            permitted = {"note_current": study_node.canDraftCurrent,
                         "note_previous": study_node.previousLessonAvailable}
            if not permitted.get(
                action.studyAction, phases.get(action.studyAction) == study_node.phase
            ):
                raise ValueError("Study action is not supported by current phase or user evidence")
            return action
        if isinstance(payload, dict) and "searchNotes" in payload:
            if not allow_lookup or not context.get("can_search_notes"):
                raise ValueError("Note search is unavailable or already used")
            lookup = NoteLookup.model_validate(payload)
            if (isinstance(lookup.searchNotes, NoteQuery) and lookup.searchNotes.scope == "personal"
                    and not request.personalNotesAvailable):
                raise ValueError("No personal notebooks are enabled")
            return lookup
        if isinstance(payload, dict) and "web_search" in payload:
            if not allow_lookup or not context.get("can_search_web"):
                raise ValueError("Web search is unavailable or already used")
            return WebLookup.model_validate(payload)
        if isinstance(payload, dict) and "lookupPrerequisite" in payload:
            if not allow_lookup or not study_node or not context.get("can_lookup_prerequisite"):
                raise ValueError("Prerequisite search is unavailable or already used")
            lookup = PrerequisiteLookup.model_validate(payload)
            learner_texts = [request.text, *(turn.text for turn in request.recent if turn.role == "you")]
            if (lookup.lookupPrerequisite.casefold() == study_node.name.strip().casefold()
                    or not any(lookup.evidence in text for text in learner_texts)):
                raise ValueError("Prerequisite lookup needs learner evidence and a different concept")
            return lookup
        if request.firstLesson is not None:
            lesson = NodeReply.model_validate(payload)
            if len(lesson.answer.strip()) < 20 or lesson.change is not None:
                raise ValueError("Formal lesson requires a complete explanation without a change request")
            if len(lesson.declaredTerms) > study_node.newTermsRemaining:
                raise ValueError("First lesson exceeds new term budget")
            return lesson
        if not request.general and isinstance(payload, dict) and "preferenceSignal" in payload:
            try:
                signal = PreferenceSignal.model_validate(payload.pop("preferenceSignal"))
                if signal.grounded(request.text):
                    payload["preferenceSignal"] = signal
            except ValueError:
                pass
        if isinstance(payload, dict) and payload.get("correction") is not None:
            try:
                NodeCorrection.model_validate(payload["correction"])
            except ValueError:
                payload["correction"] = None
        if request.general:
            if isinstance(payload, dict):
                if isinstance(payload.get("change"), dict) and payload["change"].get("kind") == "study":
                    payload.pop("change")
            return ConversationReply.model_validate(payload)
        reply = NodeReply.model_validate(payload)
        if "local" not in reply.model_fields_set:
            raise ValueError("Dialogue reply requires local context")
        return reply

    if harness.on_stage:
        harness.on_stage(f"context:{len(recent)}:{len(recalled)}")

    version = GENERAL_VERSION if request.general else NODE_VERSION

    from .library_tools import LibraryRead, LibrarySearch

    materials, web_refs = [], []
    data = trace = None

    def observe(reply):
        nonlocal data, trace, materials
        if isinstance(reply, ContextSearch):
            rows, info = harness.execute_tool("search_context", lambda: context_search(reply))
            results = context.setdefault("context_results", [])
            results.append({"query": reply.model_dump(), "status": info["status"], "records": rows})
            context["can_search_context"] = len(results) < 4
            # The first-turn example must not compete with actual tool results.
            context.pop("memory_lookup", None)
            context["can_search_web"] = False
            return info["status"] if rows else "empty"
        if isinstance(reply, (LibrarySearch, LibraryRead)):
            tool = "search_library" if isinstance(reply, LibrarySearch) else "read_library"
            result, info = harness.execute_tool(tool, lambda: library.lookup(tool, reply))
            info["used"] = bool(result["pages"])
            context.setdefault("library_results", []).append(result)
            context["can_use_library"] = library.remaining > 0
            context["can_search_web"] = False
            return info["status"] if info["used"] else "empty"
        context["can_search_web"] = False
        if isinstance(reply, WebLookup):
            found, trace = harness.execute_tool("web_search", lambda: web_search(reply.web_search))
            hits = found.results if found else []
            trace.update(used=bool(hits), requestedCount=reply.web_search.count)
            context["web_results"] = {"status": trace["status"], "results": [item.model_dump() for item in hits]}
            web_refs.extend(WebReference(title=item.title, url=item.url) for item in hits)
            if request.general:
                return trace["status"]
        context.update(can_search_notes=False, can_search_personal_notes=False, can_lookup_prerequisite=False)
        if isinstance(reply, WebLookup):
            return
        if isinstance(reply, NoteReadLookup):
            allowed = {item.noteId for item in materials if item.noteId}
            if any(str(item.noteId) not in allowed for item in reply.readNotes.notes):
                context["note_pages"] = {"status": "invalid", "notes": []}
            else:
                pages, info = harness.execute_tool("read_notes", lambda: note_read(reply.readNotes))
                context["note_pages"] = {"status": info["status"],
                                         "notes": pages.model_dump(mode="json")["notes"] if pages else []}
            context["can_read_notes"] = False
            return context["note_pages"]["status"] if context["note_pages"]["notes"] else "empty"
        if isinstance(reply, NoteLookup):
            data, trace = harness.execute_tool("search_notes", lambda: note_search(reply.searchNotes))
            if isinstance(reply.searchNotes, NoteQuery):
                if reply.searchNotes.range:
                    trace["noteRange"] = reply.searchNotes.range.model_dump(mode="json")
                if reply.searchNotes.count is not None:
                    trace["requestedCount"] = reply.searchNotes.count
        else:
            data, trace = harness.execute_tool("lookup_prerequisite", lambda: prerequisite_search(reply.lookupPrerequisite))
        evidence = data.evidence if data and isinstance(reply, PrerequisiteLookup) else None
        materials = data.materials if data else []
        trace["used"] = bool(materials or evidence)
        if evidence and evidence.name:
            trace["prerequisite"] = evidence.name
        context["note_search"] = {
            "status": trace["status"],
            "materials": [item.model_dump(include={"source", "text", "createdAt", "updatedAt", "noteId", "truncated", "summary"},
                                          exclude_none=True) for item in materials],
            "prerequisite": evidence.model_dump() if evidence else None,
        }
        if data and isinstance(data, NoteData):
            context["note_search"]["hasMore"] = data.hasMore
            if data.recentMemory:
                context["note_search"]["recentMemory"] = data.recentMemory
        if isinstance(lookup := trace.get("noteRange"), dict):
            context["note_search"]["range"] = lookup
        note_ids = {item.noteId for item in materials if item.noteId}
        context["can_read_notes"] = bool(note_read and isinstance(reply, NoteLookup) and note_ids)
        return trace["status"] if trace["used"] else "empty"

    def decide(remaining):
        if request.general:
            verification(context, remaining)
        def parser(raw):
            return parse(raw, request.general or trace is None, context.get("can_read_notes", False))

        options = {"images": tuple(library.images)} if library is not None else {}
        reply = harness.invoke("node", version, context, parser, memory_trace=memory_trace, **options)
        if isinstance(reply, (ContextSearch, LibrarySearch, LibraryRead, NoteLookup, NoteReadLookup, PrerequisiteLookup, WebLookup)):
            return Read(type(reply).__name__ + reply.model_dump_json(), lambda: observe(reply), type(reply).__name__)
        return Finish(reply)

    def stop(reason):
        if request.general and reason in ("stalled","limit","timeout"):
            return ConversationReply(answer={"stalled":"连续多次查询没有新结果。","limit":"已达到本轮执行上限。","timeout":"本轮执行已超时。"}[reason] + "已保留执行记录，可以补充线索后继续。")
        if not request.general:
            raise ValueError("Tool loop stopped: " + reason)
        def finish(final):
            def text_only(raw):
                payload = extract_json(raw, strict=False)
                if isinstance(payload, dict) and set(payload) == {"answer"}:
                    return ConversationReply.model_validate(payload)
                if isinstance(payload, dict) and set(payload) == {"askUser"}:
                    return ConversationReply(answer=Clarification.model_validate(payload["askUser"]).render())
                return ConversationReply(answer="现有资料不足以核实。你能补充一下当时的具体情况吗？")

            return harness.invoke("node", version, final, text_only, memory_trace=memory_trace)
        message = {"timeout": "本轮检索超时", "limit": "已达到本轮检索上限", "duplicate": "已停止重复检索"}
        return finish_after_reads(context, reason, finish, lambda why: ConversationReply(
            answer=message[why] + "。请缩小查询范围后再试。"))

    reply = run_loop(decide, stop, graph_run=request.graph_run)
    references = [{"noteId": item.noteId, "title": item.source} for item in materials if item.noteId]
    if isinstance(data, NoteData) and isinstance(reply, ConversationReply):
        chosen = {str(note) for note in reply.memoryNoteIds}
        references.extend({"noteId": item["noteId"], "title": item["noteTitle"]}
                          for item in data.recentMemory if item.get("noteId") in chosen and item.get("noteTitle"))
    return reply, references, web_refs, trace


def respond(request: DialogueRequest, provider: LlmProvider, harness: Harness | None = None,
            load_memory=None, understanding: NodeUnderstanding | None = None, note_search=None,
            prerequisite_search=None, web_search=None, note_read=None, library=None, context_search=None) -> DialogueResult:
    harness = harness or Harness(provider, request.requestId)
    previous = request.previous if request.previous and not request.previous.resolved else None
    formal = request.studyNode is not None and request.studyNode.phase != "discussion"
    if request.firstLesson is not None and (not formal or request.studyNode.phase not in {"queued", "explained"}):
        raise ValueError("Lesson requires a queued or explained study node")
    if not formal and previous and re.fullmatch(r"(?:这个问题|这件事)(?:我)?(?:已经)?(?:解决了|想清楚了)[。！!]*", request.text.strip()):
        harness.outcome = "resolved"
        return DialogueResult(action="reply", answer="好，这个问题就到这里。",
                              discussion=previous.model_copy(update={"resolved": True}))
    frame = previous or Discussion(originalQuestion=request.text[:2000], situation="", tension="", outcome="")
    reply, references, web_references, tool_trace = _node(
        harness, request, frame,
        request.studyNode.task.focus if request.firstLesson and request.studyNode.task else
        frame.focus or "结合用户本轮表达回应当前卡点。",
        request.nodeContext if previous else None,
        load_memory() if load_memory else None, understanding if previous else None,
        note_search, prerequisite_search, web_search, note_read, library, context_search,
    )
    if isinstance(reply, StudyAction):
        harness.outcome = "workflow"
        return DialogueResult(action="workflow", studyAction=reply.studyAction, notebookName=reply.notebookName)
    cited = {item["noteId"] for item in references}
    selected = {str(note) for note in reply.memoryNoteIds}
    for item in (*request.userMemory, *request.recentStatus):
        note_id = item.get("noteId")
        if note_id in selected and note_id not in cited and item.get("noteTitle"):
            references.append({"noteId": note_id, "title": item["noteTitle"]})
            cited.add(note_id)
    if request.firstLesson is not None:
        harness.outcome = "first_lesson"
        return DialogueResult(action="reply", answer=reply.answer.strip(), declaredTerms=reply.declaredTerms,
                              materialReferences=references, webReferences=web_references, toolTrace=tool_trace)
    local = reply.local if isinstance(reply, NodeReply) else None
    signal = reply.preferenceSignal if isinstance(reply, NodeReply) else None
    correction = reply.correction
    if correction:
        quote = correction.evidence.strip()
        correction = correction.model_copy(update={"evidence": quote}) if len(quote) >= 2 and quote in request.text else None
    reset_node = previous is None and not formal
    outcome = "local" if previous else "opened"
    change = reply.change
    if correction and change and change.kind in ("core_confusion", "progress"):
        evidence = change.evidence.strip()
        if evidence in correction.evidence or correction.evidence in evidence:
            change = None
    if change and len(quote := change.evidence.strip()) >= 2 and quote in request.text:
        if change.kind == "study" and change.goal:
            harness.outcome = "study"
            revision = _revision(harness, request, quote, "intent" if previous else "opened", frame.intentRevision)
            study_context = request.studyNode.task if request.studyNode else None
            teaching_intent = study_context.learningIntent if study_context else None
            intent = LearningIntent(
                originalQuestion=request.text[:2000], intent=change.impact.strip(),
                tension=frame.tension, confusion=local.confusion or frame.confusion,
                outcome=frame.outcome, evidence=quote, requestEvidence=quote,
                previousGoal=study_context.goal if study_context else None,
                previousIntent=teaching_intent.intent if teaching_intent else frame.intent or None,
                revisionId=revision.id, version=revision.version, sourceMessageId=revision.source_message_id,
            )
            return DialogueResult(action="study", goal=change.goal.strip(), studyIntent=intent, preferenceSignal=signal)
        if not formal and previous is not None and change.kind != "study":
            updated = _revise_frame(harness, request, frame, change)
            reset_node = change.kind == "new_topic" or updated.focus != frame.focus
            local = NodeContext() if reset_node else local
            frame = updated
            outcome = "replanned"
    harness.outcome = outcome
    if correction and local is not None:
        local = local.model_copy(update={"confusion": correction.blocker})
    new_terms = []
    if formal and request.studyNode:
        known_name = request.studyNode.name.casefold()
        new_terms = [name for name in dict.fromkeys(reply.newTerms)
                     if name.casefold() != known_name and name in reply.answer][:request.studyNode.newTermsRemaining]
    return DialogueResult(action="reply", answer=reply.answer.strip(), approach=reply.approach,
                          discussion=frame, nodeContext=None if request.general else local,
                          resetNode=reset_node, correction=correction, preferenceSignal=signal,
                          materialReferences=references, webReferences=web_references, toolTrace=tool_trace, newTerms=new_terms,
                          resumeEvidence=reply.resumeEvidence if isinstance(reply, NodeReply) else None,
                          expandedPrerequisite=tool_trace.get("prerequisite") if tool_trace else None)
