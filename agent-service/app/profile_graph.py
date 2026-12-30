"""Graphiti projection of the PostgreSQL profile. PostgreSQL still authorizes every read."""

from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from datetime import date, datetime, time, timedelta, timezone
from functools import lru_cache
import logging
import os
from typing import Literal
from uuid import NAMESPACE_URL, UUID, uuid5
from weakref import WeakValueDictionary

os.environ.setdefault("GRAPHITI_TELEMETRY_ENABLED", "false")

from graphiti_core import Graphiti
from graphiti_core.cross_encoder.openai_reranker_client import OpenAIRerankerClient
from graphiti_core.driver.neo4j_driver import Neo4jDriver
from graphiti_core.edges import EntityEdge
from graphiti_core.embedder.openai import OpenAIEmbedder, OpenAIEmbedderConfig
from graphiti_core.llm_client.config import LLMConfig
from graphiti_core.llm_client.openai_generic_client import OpenAIGenericClient
from graphiti_core.nodes import EntityNode, EpisodicNode, EpisodeType
from neo4j import GraphDatabase, Query
from openai import AsyncOpenAI
from pydantic import BaseModel, Field, ValidationError
from .provider import DeepSeekProvider

log = logging.getLogger(__name__)
_locks: WeakValueDictionary[UUID, asyncio.Lock] = WeakValueDictionary()


class ProfileEntry(BaseModel):
    memoryId: UUID
    kind: Literal["preference", "constraint", "interest", "tendency", "recent"]
    content: str = Field(min_length=1, max_length=500)
    observedOn: date
    expiresOn: date | None = None
    noteId: UUID | None = None
    messageId: UUID | None = None
    sourceVersion: UUID | None = None

    def episode_id(self, owner: UUID) -> str:
        source = self.model_dump_json(exclude_none=True)
        return str(uuid5(NAMESPACE_URL, f"a-sage/profile/{owner}/{source}"))


class SyncRequest(BaseModel):
    entries: list[ProfileEntry] = Field(max_length=80)


class CompatibleLLM(OpenAIGenericClient):
    async def generate_response(self, *args, **kwargs):
        data = await super().generate_response(*args, **kwargs)
        properties = data.get("properties")
        if isinstance(properties, dict) and (len(data) == 1 or data.get("type") == "object"):
            return properties
        return data


def enabled() -> bool:
    return bool(os.getenv("PROFILE_GRAPH_URI"))


def shared_embeddings_enabled() -> bool:
    return os.getenv("SHARED_EMBEDDING_ENABLED", "false").strip().lower() == "true"


def _connection() -> tuple[str, str, str]:
    return (os.environ["PROFILE_GRAPH_URI"], os.getenv("PROFILE_GRAPH_USER", "neo4j"),
            os.environ["PROFILE_GRAPH_PASSWORD"])


def _id(key: str) -> str:
    return str(uuid5(NAMESPACE_URL, f"a-sage/profile/{key}"))


def _api_url(name: str, default: str) -> str:
    root = os.getenv(name, default).rstrip("/")
    return root if root.endswith("/v1") else root + "/v1"


@lru_cache(maxsize=1)
def _driver() -> Neo4jDriver:
    return Neo4jDriver(*_connection())


@asynccontextmanager
async def _graph(provider: DeepSeekProvider | None, ingest: bool):
    # The cleanup path only reads and deletes Neo4j data. It receives no usable provider credentials.
    key = provider.api_key if ingest and provider is not None else "unused-cleanup-only"
    model = provider.model if provider is not None else "deepseek-flash"
    endpoint = provider.base_url if provider and provider.compatible else "https://api.deepseek.com/v1"
    async with AsyncOpenAI(api_key=key, base_url=endpoint) as api, AsyncOpenAI(
        api_key=os.environ["EMBEDDING_API_KEY"] if ingest else "unused-cleanup-only",
        base_url=_api_url("EMBEDDING_BASE_URL", "https://api.siliconflow.cn"),
    ) as embed_api:
        embedder = OpenAIEmbedder(OpenAIEmbedderConfig(
            embedding_model=os.getenv("EMBEDDING_MODEL", "BAAI/bge-m3"),
            embedding_dim=int(os.getenv("PROFILE_GRAPH_EMBEDDING_DIM", "1024"))), client=embed_api)
        llm = CompatibleLLM(LLMConfig(api_key=key, model=model, small_model=model, temperature=0), client=api)
        yield Graphiti(graph_driver=_driver(), llm_client=llm, embedder=embedder,
                       cross_encoder=OpenAIRerankerClient(client=api))


@lru_cache(maxsize=1)
def _reader():
    uri, user, password = _connection()
    return GraphDatabase.driver(uri, auth=(user, password), connection_timeout=0.3,
                                connection_acquisition_timeout=0.5, max_transaction_retry_time=0)


async def close() -> None:
    if _driver.cache_info().currsize:
        await _driver().close()
        _driver.cache_clear()
    if _reader.cache_info().currsize:
        _reader().close()
        _reader.cache_clear()


async def synchronize(owner: UUID, entries: list[ProfileEntry], provider: DeepSeekProvider | None = None) -> bool:
    """Refresh one entry per leased job. Return whether more work is pending."""
    lock = _locks.setdefault(owner, asyncio.Lock())
    ingest = provider is not None and shared_embeddings_enabled() and bool(os.getenv("EMBEDDING_API_KEY"))
    async with asyncio.timeout(100), lock, _graph(provider, ingest) as graph:
        group = f"sage-profile-{owner}"
        wanted = {item.episode_id(owner): item for item in sorted(entries, key=lambda entry: entry.observedOn)}
        records, _, _ = await graph.driver.execute_query(
            "MATCH (n:Episodic {group_id: $group}) RETURN n.uuid AS id, n.sage_ready AS ready", group=group)
        state = {row["id"]: row["ready"] for row in records}
        stale = state.keys() - wanted.keys()
        for episode_id in list(stale)[:8]:
            # Recover attribution even if the edge was committed just before the job failed.
            await graph.driver.execute_query("""
                MATCH (episode:Episodic {uuid: $key, group_id: $group})
                OPTIONAL MATCH ()-[edge:RELATES_TO {group_id: $group}]->()
                WHERE $key IN edge.episodes
                WITH episode, collect(edge.uuid) AS edges SET episode.entity_edges = edges
                """, key=episode_id, group=group)
            await graph.remove_episode(episode_id, group_id=group)
        if len(stale) > 8:
            return True
        missing = [(key, item) for key, item in wanted.items() if not state.get(key)]
        if not missing or not ingest:
            return False
        key, entry = missing[0]
        await _ingest(graph, group, key, entry, key in state)
        return len(missing) > 1


async def _ingest(graph: Graphiti, group: str, key: str, entry: ProfileEntry, reserved: bool) -> None:
    ref = datetime.combine(entry.observedOn, time.min, tzinfo=timezone.utc)
    until = datetime.combine(entry.expiresOn + timedelta(days=1), time.min, tzinfo=timezone.utc) \
        if entry.expiresOn else None
    source = "Authorized A-sage profile entry"
    now = datetime.now(timezone.utc)
    episode = EpisodicNode(uuid=key, name=str(entry.memoryId), group_id=group, labels=[],
                           source=EpisodeType.text, content=entry.content, source_description=source,
                           created_at=now, valid_at=ref)
    if not reserved:
        await episode.save(graph.driver)
    learner = EntityNode(uuid=_id(f"{group}/learner"), name="Learner", group_id=group, created_at=now)
    category = EntityNode(uuid=_id(f"{group}/{entry.kind}"), name=entry.kind, group_id=group, created_at=now)
    relation = EntityEdge(uuid=_id(f"{key}/observation"), group_id=group, created_at=now,
                          name="PROFILE_OBSERVATION", fact=entry.content, episodes=[key], valid_at=ref,
                          invalid_at=until, source_node_uuid=learner.uuid, target_node_uuid=category.uuid)
    result = await graph.add_triplet(learner, relation, category, episode=episode)
    await graph.driver.execute_query("""
        MATCH (episode:Episodic {uuid: $key, group_id: $group})
        SET episode.entity_edges = $edges, episode.sage_ready = true
        WITH episode UNWIND $mentions AS mention
        MATCH (entity:Entity {uuid: mention.node, group_id: $group})
        MERGE (episode)-[link:MENTIONS {uuid: mention.id}]->(entity)
        SET link.group_id = $group, link.created_at = datetime()
        """, key=key, group=group, edges=[edge.uuid for edge in result.edges if key in edge.episodes],
        mentions=[{"node": node.uuid, "id": _id(f"{key}/mentions/{node.uuid}")} for node in result.nodes])


def related_evidence(owner: UUID, entries: list[dict]) -> list[list[dict]]:
    if not enabled() or len(entries) < 2:
        return []
    allowed = {}
    for raw in entries:
        try:
            entry = ProfileEntry.model_validate(raw)
        except ValidationError:
            continue
        allowed[entry.episode_id(owner)] = {key: raw[key] for key in (
            "kind", "content", "observedOn", "expiresOn", "noteId", "noteTitle", "messageId") if key in raw}
    if len(allowed) < 2:
        return []
    try:
        rows, _, _ = _reader().execute_query(Query("""
            MATCH (source:Episodic {group_id: $group})
            WHERE source.uuid IN $allowed AND source.sage_ready
            WITH collect(source.uuid) AS approved, collect(source.entity_edges) AS edge_lists
            UNWIND edge_lists AS edge_ids
            UNWIND edge_ids AS edge_id
            WITH DISTINCT approved, edge_id
            MATCH ()-[edge:RELATES_TO {uuid: edge_id, group_id: $group}]->()
            WHERE (edge.invalid_at IS NULL OR edge.invalid_at > datetime()) AND size(edge.episodes) > 1
                AND all(id IN edge.episodes WHERE id IN approved)
            RETURN DISTINCT edge.episodes AS sources LIMIT 8
            """, timeout=0.3), group=f"sage-profile-{owner}", allowed=list(allowed), routing_="r")
    except Exception as error:
        log.warning("画像证据读取暂不可用，错误类型 %s", type(error).__name__)
        return []
    # Use the authorized PostgreSQL excerpts, since an edge's wording can outlive a removed source.
    return [[allowed[key] for key in dict.fromkeys(row["sources"])] for row in rows
            if all(key in allowed for key in row["sources"])]
