CREATE TABLE app.workspace_task_suggestions (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    source_note_id UUID NOT NULL REFERENCES app.notes(id) ON DELETE CASCADE,
    title TEXT NOT NULL CHECK (char_length(title) BETWEEN 1 AND 200),
    title_key TEXT NOT NULL CHECK (char_length(title_key) BETWEEN 1 AND 200),
    reason TEXT NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 500),
    evidence TEXT NOT NULL CHECK (char_length(evidence) BETWEEN 1 AND 240),
    state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'accepted', 'dismissed')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (owner_id, title_key)
);

ALTER TABLE app.workspace_task_suggestions ENABLE ROW LEVEL SECURITY;

CREATE POLICY workspace_task_suggestions_owner ON app.workspace_task_suggestions
    USING (owner_id = nullif(current_setting('app.uid', true), '')::uuid)
    WITH CHECK (owner_id = nullif(current_setting('app.uid', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_business') THEN
        GRANT SELECT, INSERT, UPDATE ON app.workspace_task_suggestions TO app_business;
    END IF;
END $$;
