-- Only source references and execution states are retained here. No copies of private text.
CREATE TABLE app.profile_task_steps (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(), owner_id uuid NOT NULL, task_id uuid NOT NULL,
    happened timestamptz NOT NULL DEFAULT clock_timestamp(), status text NOT NULL,
    FOREIGN KEY(task_id,owner_id) REFERENCES app.workspace_tasks(id,owner_id) ON DELETE CASCADE
);
CREATE INDEX task_steps_owner ON app.profile_task_steps(owner_id,task_id,happened);
CREATE TABLE app.profile_assessments (
    memory_id uuid PRIMARY KEY REFERENCES app.user_memory ON DELETE CASCADE,
    owner_id uuid NOT NULL REFERENCES app.users ON DELETE CASCADE,
    approved boolean NOT NULL, refs jsonb NOT NULL CHECK(jsonb_array_length(refs) BETWEEN 1 AND 12),
    checked_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX assessment_owner ON app.profile_assessments(owner_id);
CREATE TABLE app.note_profile_diagnostics (
    owner_id uuid NOT NULL REFERENCES app.users ON DELETE CASCADE,
    note_id uuid PRIMARY KEY REFERENCES app.notes ON DELETE CASCADE, revision uuid NOT NULL,
    proposed int NOT NULL, applied int NOT NULL, decisions jsonb NOT NULL
);
DO $$ DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['profile_task_steps','profile_assessments','note_profile_diagnostics'] LOOP
        EXECUTE format('ALTER TABLE app.%I ENABLE ROW LEVEL SECURITY',t);
        EXECUTE format('CREATE POLICY own ON app.%I USING (owner_id=nullif(current_setting(''app.uid'',true),'''')::uuid)',t);
        IF EXISTS(SELECT FROM pg_roles WHERE rolname='app_business') THEN
            EXECUTE format('GRANT SELECT,INSERT,UPDATE,DELETE ON app.%I TO app_business',t);
        END IF;
    END LOOP;
END $$;

CREATE FUNCTION app.track_profile_task() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO app.profile_task_steps(owner_id,task_id,status) VALUES(NEW.owner_id,NEW.id,NEW.status);
    RETURN NEW;
END $$;
CREATE TRIGGER track_profile_task AFTER UPDATE OF status ON app.workspace_tasks
FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status) EXECUTE FUNCTION app.track_profile_task();

-- One episode per task across its calendar slots and status updates. A review is context only.
CREATE VIEW app.profile_experiences WITH (security_invoker=true) AS
WITH raw AS (
    SELECT m.owner_id, CASE WHEN p.chief_id IS NULL THEN 'dialogue' ELSE 'chief' END AS source,
        p.id AS ref, 'message:'||p.id AS episode, m.created_at AS happened, q.detail
    FROM app.profile_messages m JOIN app.profile_message_ids p ON (p.owner_id,p.id)=(m.owner_id,m.id)
    JOIN LATERAL (
        SELECT left(string_agg(DISTINCT fragment,' · ' ORDER BY fragment),1200) AS detail
        FROM app.user_memory u CROSS JOIN LATERAL (
            SELECT u.evidence AS fragment WHERE u.source_message_id=m.id
            UNION ALL
            SELECT item->>'quote' FROM jsonb_array_elements(u.profile_evidence) item
            WHERE item->>'messageId'=m.id::text
        ) fragments
        WHERE u.owner_id=m.owner_id AND u.state<>'dismissed' AND u.replaced_by IS NULL
          AND length(fragment)>=2 AND strpos(m.content,fragment)>0
    ) q ON q.detail IS NOT NULL
    WHERE m.role='you' AND m.meta->>'sourceNoteId' IS NULL
    UNION ALL
    SELECT m.owner_id,'note',m.id,'note:'||s.id||':'||s.memory_revision,n.updated_at,m.evidence
    FROM app.user_memory m JOIN app.note_memory_sources s ON (s.owner_id,s.id,s.memory_revision)=(m.owner_id,m.source_note_id,m.note_revision)
    JOIN app.notes n ON (n.owner_id,n.id)=(s.owner_id,s.id)
    WHERE m.state<>'dismissed' AND m.replaced_by IS NULL AND m.evidence IS NOT NULL
    UNION ALL
    SELECT e.owner_id,'event',e.feedback_version,CASE WHEN e.task_id IS NULL THEN 'event:'||e.id ELSE 'task:'||e.task_id END,
        e.starts_at AT TIME ZONE 'Asia/Shanghai',concat_ws(' · ',e.title,e.outcome,e.actual_minutes||' min')
    FROM app.workspace_events e WHERE e.outcome IS NOT NULL
    UNION ALL
    SELECT s.owner_id,'task',s.id,'task:'||s.task_id,s.happened,concat_ws(' · ',t.title,s.status)
    FROM app.profile_task_steps s JOIN app.workspace_tasks t ON (t.owner_id,t.id)=(s.owner_id,s.task_id)
    UNION ALL
    SELECT r.owner_id,'reflection',r.evidence_id,'review:'||r.evidence_id,r.day::timestamp AT TIME ZONE 'Asia/Shanghai',left(r.reflection,1200)
    FROM app.daily_reviews r WHERE NOT r.dismissed AND btrim(r.reflection)<>''
)
SELECT raw.*,encode(sha256(convert_to(jsonb_build_array(episode,extract(epoch from happened),detail)::text,'UTF8')),'hex') AS version FROM raw;

CREATE VIEW app.live_profile_assessments WITH (security_invoker=true) AS
SELECT a.* FROM app.profile_assessments a
WHERE NOT EXISTS(SELECT FROM jsonb_array_elements(a.refs) r WHERE NOT EXISTS (
    SELECT FROM app.profile_experiences x WHERE x.owner_id=a.owner_id AND x.source=r->>'source'
      AND x.ref=(r->>'ref')::uuid AND x.version=r->>'version'));

CREATE FUNCTION app.clear_assessment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM app.profile_assessments WHERE owner_id=OLD.owner_id AND memory_id=OLD.id;
    RETURN NEW;
END $$;
CREATE TRIGGER clear_assessment AFTER UPDATE OF content,state,source_message_id,note_revision,profile_evidence,replaced_by,observed_on
ON app.user_memory FOR EACH ROW EXECUTE FUNCTION app.clear_assessment();

DO $$ BEGIN
    IF EXISTS(SELECT FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT ON app.profile_experiences,app.live_profile_assessments TO app_business;
    END IF;
END $$;
