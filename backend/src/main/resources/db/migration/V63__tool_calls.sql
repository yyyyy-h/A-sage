CREATE TABLE app.tool_calls (
    owner_id uuid NOT NULL REFERENCES app.users ON DELETE CASCADE,
    kind text NOT NULL,
    turn_id uuid NOT NULL,
    call_id uuid NOT NULL,
    attempt int NOT NULL,
    operation text NOT NULL CHECK (operation IN ('read','submit')),
    fingerprint text NOT NULL,
    state text NOT NULL CHECK (state IN ('RUNNING','UNKNOWN','SUCCEEDED','FAILED')),
    receipt jsonb,
    started timestamptz NOT NULL DEFAULT clock_timestamp(),
    uncertain_at timestamptz,
    finished timestamptz,
    PRIMARY KEY (owner_id,kind,turn_id,call_id)
);
ALTER TABLE app.tool_calls ENABLE ROW LEVEL SECURITY;
CREATE POLICY tool_calls_owner ON app.tool_calls
    USING (owner_id = nullif(current_setting('app.uid',true),'')::uuid);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT,INSERT,UPDATE ON app.tool_calls TO app_business;
    END IF;
END $$;
