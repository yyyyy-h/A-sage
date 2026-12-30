-- psql -X -v owner=<account UUID> -f scripts/audit-profile.sql
-- Aggregate output only. V70 and V71. Never infer an account from activity volume.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL app.uid = :'owner';
SET LOCAL TIME ZONE 'Asia/Shanghai';

SELECT p.chief_id IS NOT NULL AS chief,j.historical,j.outcome,count(*) AS jobs,
       sum((diagnostics->>'proposed')::int) AS proposed,
       sum((diagnostics->>'accepted')::int) AS accepted,
       sum((diagnostics->>'applied')::int) AS applied
FROM app.dialogue_profile_jobs j JOIN app.profile_message_ids p ON (p.owner_id,p.id)=(j.owner_id,j.message_id)
WHERE j.owner_id=:'owner' GROUP BY 1,2,3 ORDER BY 1,2,3;

SELECT historical,k AS validation_reason,sum(v::int) AS signals
FROM app.dialogue_profile_jobs j, LATERAL jsonb_each_text(j.diagnostics->'reasons') f(k,v)
WHERE owner_id=:'owner' GROUP BY 1,2 ORDER BY 1,2;

SELECT count(*) AS ordinary_without_job,
       count(*) FILTER(WHERE EXISTS (SELECT FROM app.user_memory u WHERE u.owner_id=m.owner_id
         AND (m.id=u.source_message_id OR m.id=ANY(u.supporting_messages)))) AS already_referenced
FROM app.conversation_messages m WHERE m.owner_id=:'owner' AND role='you'
  AND NOT EXISTS (SELECT FROM app.dialogue_profile_jobs j WHERE j.owner_id=m.owner_id AND j.message_id=m.id);
SELECT count(*) AS unregistered_chief,count(*) FILTER(WHERE created_at>=current_date) AS today
FROM app.profile_history_chief WHERE owner_id=:'owner' AND length(btrim(words)) BETWEEN 2 AND 20000;

-- Mirror UserMemory.BASE + VISIBLE for stable memories only.
WITH visible AS (
 SELECT m.* FROM app.user_memory m
 WHERE m.owner_id=:'owner' AND m.kind<>'recent' AND m.state IN ('confirmed','candidate') AND m.replaced_by IS NULL
 AND (m.evidence IS NULL OR m.source_message_id IS NOT NULL OR m.origin_note_id IS NOT NULL)
 AND (m.source_message_id IS NULL OR EXISTS (SELECT FROM app.profile_messages p
     WHERE p.owner_id=m.owner_id AND p.id=m.source_message_id))
 AND (m.source_note_id IS NULL OR EXISTS (SELECT FROM app.notes n LEFT JOIN app.notebooks b
     ON b.owner_id=n.owner_id AND b.id=n.notebook_id WHERE n.owner_id=m.owner_id AND n.id=m.source_note_id
     AND n.deleted_at IS NULL AND n.status='active' AND coalesce(n.personal_context,b.use_for_personal_context,false)))
 AND (m.note_revision IS NULL OR EXISTS (SELECT FROM app.note_memory_sources s
     WHERE s.owner_id=m.owner_id AND s.id=m.source_note_id AND s.memory_revision=m.note_revision))
 AND (m.profile_topic IS NULL OR (jsonb_array_length(m.profile_evidence)>0 AND NOT EXISTS (
     SELECT FROM jsonb_array_elements(m.profile_evidence) e WHERE NOT EXISTS (
       SELECT FROM app.profile_messages p WHERE p.owner_id=m.owner_id AND p.id=(e->>'messageId')::uuid
       AND p.role='you' AND p.meta->>'sourceNoteId' IS NULL AND strpos(p.content,e->>'quote')>0))))
)
SELECT v.state,j.historical AS anchor_history,count(*) AS visible_long_term,
       count(v.dimensions) AS labelled_or_abstained,count(*) FILTER(WHERE v.dimensions='[]') AS abstained,
       count(*) FILTER(WHERE cardinality(v.supporting_messages)=3) AS three_refs,
       count(*) FILTER(WHERE cardinality(v.supporting_messages)=3 AND s.span>=interval '24 hours') AS spans_day
FROM visible v LEFT JOIN app.dialogue_profile_jobs j ON j.message_id=v.source_message_id AND j.owner_id=v.owner_id
CROSS JOIN LATERAL (SELECT max(created_at)-min(created_at) AS span FROM app.profile_messages p
    WHERE p.owner_id=v.owner_id AND p.id=ANY(v.supporting_messages)) s GROUP BY 1,2 ORDER BY 1,2;

SELECT count(*) AS authorized_notes,count(s.id) AS automatic_sources,
       count(*) FILTER(WHERE EXISTS(SELECT FROM app.user_memory m WHERE m.owner_id=n.owner_id
       AND m.origin_note_id=n.id AND m.note_revision=n.memory_revision AND m.state<>'dismissed')) AS has_current_output
FROM app.notes n LEFT JOIN app.notebooks b ON b.owner_id=n.owner_id AND b.id=n.notebook_id
LEFT JOIN app.note_memory_sources s ON s.owner_id=n.owner_id AND s.id=n.id
WHERE n.owner_id=:'owner' AND n.status='active' AND n.deleted_at IS NULL
AND coalesce(n.personal_context,b.use_for_personal_context,false);

SELECT count(*) AS events,count(outcome) AS outcomes,count(actual_minutes) AS timed FROM app.workspace_events WHERE owner_id=:'owner';
SELECT status,count(*) FROM app.workspace_tasks WHERE owner_id=:'owner' GROUP BY 1;
SELECT count(*) AS reviews,count(result) AS results,count(nullif(reflection,'')) AS supplemented
FROM app.daily_reviews WHERE owner_id=:'owner' AND NOT dismissed;
-- Historical jobs without decisions cannot be attributed retrospectively.
SELECT coalesce(j.diagnostics->>'reviewStatus','unknown') AS review_status,
       coalesce(d->>'outcome','unrecorded') AS decision,d->>'reason' AS reason,count(*)
FROM app.dialogue_profile_jobs j LEFT JOIN LATERAL jsonb_array_elements(j.diagnostics->'decisions') d ON true
WHERE j.owner_id=:'owner' AND j.finished_at IS NOT NULL GROUP BY 1,2,3;
SELECT to_regclass('app.live_profile_assessments') IS NOT NULL AS has_assessments \gset
\if :has_assessments
SELECT approved,count(*) FROM app.live_profile_assessments WHERE owner_id=:'owner' GROUP BY 1;
SELECT d->>'outcome',d->>'reason',count(*) FROM app.note_profile_diagnostics n,
    LATERAL jsonb_array_elements(n.decisions) d WHERE n.owner_id=:'owner' GROUP BY 1,2;
\endif
ROLLBACK;
