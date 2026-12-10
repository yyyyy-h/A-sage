CREATE TABLE app.workspace_tasks (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    title TEXT NOT NULL CHECK (char_length(btrim(title)) BETWEEN 1 AND 200),
    description TEXT NOT NULL DEFAULT '' CHECK (char_length(description) <= 2000),
    status TEXT NOT NULL DEFAULT 'todo' CHECK (status IN ('todo', 'doing', 'done')),
    due_on DATE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (id, owner_id)
);

CREATE TABLE app.workspace_events (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    task_id UUID,
    title TEXT NOT NULL CHECK (char_length(btrim(title)) BETWEEN 1 AND 200),
    description TEXT NOT NULL DEFAULT '' CHECK (char_length(description) <= 2000),
    starts_at TIMESTAMP NOT NULL,
    ends_at TIMESTAMP NOT NULL CHECK (ends_at > starts_at),
    all_day BOOLEAN NOT NULL,
    FOREIGN KEY (task_id, owner_id) REFERENCES app.workspace_tasks(id, owner_id) ON DELETE SET NULL (task_id)
);

CREATE INDEX workspace_tasks_owner ON app.workspace_tasks(owner_id, created_at);
CREATE INDEX workspace_events_owner_start ON app.workspace_events(owner_id, starts_at);
CREATE INDEX workspace_events_task ON app.workspace_events(task_id, owner_id);

ALTER TABLE app.workspace_tasks ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.workspace_events ENABLE ROW LEVEL SECURITY;
CREATE POLICY workspace_tasks_owner_isolation ON app.workspace_tasks
    USING (owner_id = nullif(current_setting('app.uid', true), '')::uuid);
CREATE POLICY workspace_events_owner_isolation ON app.workspace_events
    USING (owner_id = nullif(current_setting('app.uid', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_business') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON app.workspace_tasks, app.workspace_events TO app_business;
    END IF;
END $$;
