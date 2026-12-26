"""Note search and page reads available to both conversation modes."""
from datetime import date
from typing import Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, model_validator

from .contract import Material
from .data_gateway import ReadTools, data_query
from .tool_registry import Tool, ToolRegistry


class NoteHit(Material):
    text: str = Field(max_length=4000)
    noteId: str | None = None
    createdAt: str | None = None
    updatedAt: str | None = None
    truncated: bool = False
    summary: str | None = Field(default=None, max_length=1800)


class NoteData(BaseModel):
    materials: list[NoteHit] = Field(max_length=20)
    hasMore: bool = False
    recentMemory: list[dict] = Field(default_factory=list, max_length=10)


class NoteDateQuery(BaseModel):
    model_config = ConfigDict(extra="forbid")
    startDate: date
    endDate: date
    field: Literal["created", "updated"]

    @model_validator(mode="after")
    def validate_order(self):
        if self.startDate >= self.endDate:
            raise ValueError("Note date range must be nonempty")
        return self


class NoteQuery(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    text: str | None = Field(default=None, max_length=200)
    range: NoteDateQuery | None = None
    count: int | None = Field(default=None, strict=True, ge=1, le=20)
    scope: Literal["all", "personal"] | None = None

    @model_validator(mode="after")
    def require_filter(self):
        if not self.text and not self.range:
            raise ValueError("Note search requires text or a date range")
        if self.scope == "personal" and (self.text or not self.range):
            raise ValueError("Personal notes require a date range")
        return self


class NoteReadSelector(BaseModel):
    model_config = ConfigDict(extra="forbid")
    noteId: UUID
    offset: int | None = Field(default=None, ge=0, le=200000)
    focus: str | None = Field(default=None, max_length=120)


class NoteReadQuery(BaseModel):
    model_config = ConfigDict(extra="forbid")
    notes: list[NoteReadSelector] = Field(min_length=1, max_length=3)


class NotePages(BaseModel):
    class Page(BaseModel):
        noteId: UUID
        source: str
        text: str = Field(max_length=4000)
        offset: int
        totalChars: int
        truncated: bool

    notes: list[Page] = Field(max_length=3)


REGISTRY = ToolRegistry(
    Tool(
        name="search_notes", version=4, roles=frozenset({"dialogue_node"}),
        reason="从当前账户笔记检索本轮问题的相关材料",
        input_model=NoteQuery, output_model=NoteData,
        handler=data_query("notes"),
        result_count=lambda result: len(result.materials) + len(result.recentMemory),
    ),
    Tool(
        name="read_note_pages", version=1, roles=frozenset({"dialogue_node"}),
        reason="核对本轮检索命中笔记中的原文",
        input_model=NoteReadQuery, output_model=NotePages,
        handler=data_query("notes/read"),
        result_count=lambda result: len(result.notes),
    ),
)


class NoteReads(ReadTools):
    def __init__(self, capability, base_url, time_zone="UTC"):
        super().__init__(REGISTRY, "dialogue_node", capability, base_url, time_zone)
