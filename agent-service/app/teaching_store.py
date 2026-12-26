"""Python 持有的教学现场与学习计划。每次访问使用事务级租户标识。"""

import os
from uuid import UUID

from .contract import TeachingTask
from .dialogue_store import DialogueStore


class PostgresTeachingStore(DialogueStore):
    _PLAN_KEY = "owner_id = %s and conversation_id = %s and session_id = %s and version_id = %s"

    def read(self, owner: UUID, conversation: UUID, session: UUID, term: UUID) -> tuple[str, dict | None] | None:
        with self._connect() as conn:
            conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
            row = conn.execute("""
                select explanation, teaching_task from teaching.lesson_scenes
                where owner_id = %s and conversation_id = %s and session_id = %s and term_id = %s
                """, (owner, conversation, session, term)).fetchone()
            return row

    def save(self, owner: UUID, conversation: UUID, session: UUID, term: UUID,
             explanation: str, task: TeachingTask | None) -> None:
        from psycopg.types.json import Jsonb
        with self._connect() as conn:
            conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
            conn.execute("""
                insert into teaching.lesson_scenes (owner_id, conversation_id, session_id, term_id, explanation, teaching_task)
                values (%s, %s, %s, %s, %s, %s)
                on conflict (owner_id, conversation_id, session_id, term_id)
                do update set explanation = excluded.explanation, teaching_task = excluded.teaching_task, updated_at = now()
                where teaching.lesson_scenes.explanation is distinct from excluded.explanation
                   or teaching.lesson_scenes.teaching_task is distinct from excluded.teaching_task
                """, (owner, conversation, session, term, explanation,
                      Jsonb(task.model_dump(mode="json", exclude_none=True)) if task else None))

    def read_plan(self, owner: UUID, conversation: UUID, session: UUID, version: UUID) -> dict | None:
        with self._connect() as conn:
            conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
            row = conn.execute(f"select plan from teaching.plan_versions where {self._PLAN_KEY}",
                               (owner, conversation, session, version)).fetchone()
            return row[0] if row is not None else None

    def save_plan(self, owner: UUID, conversation: UUID, session: UUID, version: UUID, plan: dict) -> bool:
        with self._connect() as conn:
            conn.execute("select set_config('teaching.owner_id', %s, true)", (str(owner),))
            return self.insert_plan(conn, owner, conversation, session, version, plan)

    @classmethod
    def insert_plan(cls, conn, owner: UUID, conversation: UUID, session: UUID, version: UUID, plan: dict) -> bool:
        from psycopg.types.json import Jsonb
        key = (owner, conversation, session, version)
        insert = conn.execute("""
            insert into teaching.plan_versions (owner_id, conversation_id, session_id, version_id, plan)
            values (%s, %s, %s, %s, %s) on conflict do nothing
            """, (*key, Jsonb(plan)))
        if insert.rowcount == 1:
            return True
        # This statement can see a concurrent insert that won the unique-key check.
        row = conn.execute(f"select plan = %s from teaching.plan_versions where {cls._PLAN_KEY}",
                           (Jsonb(plan), *key)).fetchone()
        return row is not None and row[0]


def configured_store() -> PostgresTeachingStore | None:
    host = os.environ.get("TEACHING_DB_HOST")
    password = os.environ.get("TEACHING_DB_PASSWORD")
    return PostgresTeachingStore(host, password) if host and password else None
