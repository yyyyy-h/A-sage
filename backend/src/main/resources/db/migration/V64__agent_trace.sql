CREATE TABLE app.agent_trace (
    owner_id uuid NOT NULL REFERENCES app.users ON DELETE CASCADE,
    kind text NOT NULL,
    turn_id uuid NOT NULL,
    seq bigint GENERATED ALWAYS AS IDENTITY,
    attempt integer NOT NULL,
    stage text NOT NULL,
    label text NOT NULL,
    elapsed_ms integer NOT NULL,
    budget jsonb NOT NULL,
    PRIMARY KEY(owner_id,kind,turn_id,seq)
);
ALTER TABLE app.agent_trace ENABLE ROW LEVEL SECURITY;
CREATE POLICY agent_trace_owner ON app.agent_trace
    USING (owner_id = nullif(current_setting('app.uid',true),'')::uuid);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT,INSERT ON app.agent_trace TO app_business;
    END IF;
END $$;
