"""Optional conversation history, compression and trace storage.

Use the existing tables during migration so old conversations retain their memory.
"""
import os
from dataclasses import asdict
from uuid import UUID

from .contract import NodeCorrection, NodeUnderstanding
from .dialogue_memory import MemoryEntry, MemorySegment, MemoryStoreError


class TraceWriteError(RuntimeError):
    pass


class DialogueStore:
    def __init__(self, host: str, password: str) -> None:
        self.host = host
        self.password = password

    def _connect(self):
        import psycopg
        return psycopg.connect(host=self.host, dbname="notes", user="teaching_runtime",
                               password=self.password, connect_timeout=3,
                               options="-c statement_timeout=2500")

    def save_dialogue_trace(self, owner: UUID, conversation: UUID | None, harness) -> None:
        from psycopg import Error
        from psycopg.types.json import Jsonb
        try:
            with self._connect() as conn:
                conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
                conn.execute("""
                    insert into teaching.dialogue_traces (owner_id, request_id, conversation_id, outcome, invocations)
                    values (%s, %s, %s, %s, %s) on conflict do nothing
                    """, (owner, harness.request_id, conversation, harness.outcome,
                          Jsonb([asdict(item) for item in harness.invocations])))
        except Error as error:
            raise TraceWriteError from error

    def read_dialogue_trace(self, owner: UUID, request: UUID) -> dict | None:
        with self._connect() as conn:
            conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
            row = conn.execute("""
                select outcome, invocations from teaching.dialogue_traces where owner_id = %s and request_id = %s
                """, (owner, request)).fetchone()
            return {"requestId": request, "outcome": row[0], "invocations": row[1]} if row else None

    def read_node_understanding(self, owner: UUID, conversation: UUID, scope: UUID) -> NodeUnderstanding | None:
        from psycopg import Error
        try:
            with self._connect() as conn:
                conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
                row = conn.execute("""
                    select version, source_message_id, correction from teaching_workflow.node_understanding
                    where owner_id = %s and conversation_id = %s and scope_id = %s
                    order by version desc limit 1
                    """, (owner, conversation, scope)).fetchone()
                return NodeUnderstanding(version=row[0], source_message_id=row[1], correction=row[2]) if row else None
        except Error as error:
            raise MemoryStoreError from error

    def save_node_correction(self, owner: UUID, conversation: UUID, scope: UUID, version: int,
                             source: UUID, correction: NodeCorrection) -> bool:
        from psycopg import Error
        from psycopg.types.json import Jsonb
        try:
            with self._connect() as conn:
                conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
                result = conn.execute("""
                    insert into teaching_workflow.node_understanding
                        (owner_id, conversation_id, scope_id, version, source_message_id, correction)
                    values (%s, %s, %s, %s, %s, %s) on conflict do nothing
                    """, (owner, conversation, scope, version, source, Jsonb(correction.model_dump())))
                return result.rowcount == 1
        except Error as error:
            raise MemoryStoreError from error

    def read_dialogue_memory(self, owner: UUID, conversation: UUID, topic: UUID) -> list[MemorySegment]:
        from psycopg import Error
        try:
            with self._connect() as conn:
                conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
                rows = conn.execute("""
                    select message_ids, entries from teaching_workflow.dialogue_memory_segments
                    where owner_id = %s and conversation_id = %s and topic_id = %s
                    order by created_at desc, first_message_id desc
                    """, (owner, conversation, topic)).fetchall()
                return [MemorySegment(ids, [MemoryEntry.model_validate(entry) for entry in entries])
                        for ids, entries in rows]
        except Error as error:
            raise MemoryStoreError from error

    def save_dialogue_memory(self, owner: UUID, conversation: UUID, topic: UUID,
                             segment: MemorySegment) -> MemorySegment:
        from psycopg import Error
        from psycopg.types.json import Jsonb
        key = (owner, conversation, topic, segment.message_ids[0])
        try:
            with self._connect() as conn:
                conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
                inserted = conn.execute("""
                    insert into teaching_workflow.dialogue_memory_segments
                        (owner_id, conversation_id, topic_id, first_message_id, last_message_id, message_ids, entries)
                    values (%s, %s, %s, %s, %s, %s, %s) on conflict do nothing
                    """, (*key, segment.message_ids[-1], segment.message_ids,
                          Jsonb([entry.model_dump(mode="json") for entry in segment.entries])))
                if inserted.rowcount:
                    return segment
                ids, entries = conn.execute("""
                    select message_ids, entries from teaching_workflow.dialogue_memory_segments
                    where owner_id = %s and conversation_id = %s and topic_id = %s and first_message_id = %s
                    """, key).fetchone()
                return MemorySegment(ids, [MemoryEntry.model_validate(entry) for entry in entries])
        except Error as error:
            raise MemoryStoreError from error


def configured_dialogue_store() -> DialogueStore | None:
    host = os.getenv("TEACHING_DB_HOST")
    password = os.getenv("TEACHING_DB_PASSWORD")
    return DialogueStore(host, password) if host and password else None
