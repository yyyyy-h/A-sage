-- Only the tenant can read request bodies or saved operation arguments.
CREATE TABLE app.chief_runs (
    owner_id uuid PRIMARY KEY REFERENCES app.users ON DELETE CASCADE,
    turn_id uuid NOT NULL,
    lease uuid NOT NULL,
    request jsonb NOT NULL,
    commands jsonb NOT NULL DEFAULT '[]',
    attempts integer NOT NULL DEFAULT 1,
    started timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires timestamptz NOT NULL DEFAULT clock_timestamp() + interval '30 seconds'
);
ALTER TABLE app.chief_runs ENABLE ROW LEVEL SECURITY;
CREATE POLICY chief_runs_owner ON app.chief_runs
    USING (owner_id = nullif(current_setting('app.uid', true), '')::uuid);
CREATE INDEX chief_runs_expiry ON app.chief_runs(expires);

CREATE FUNCTION app.expired_chief_runs() RETURNS TABLE(uid uuid, turn uuid)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog AS $$
    SELECT owner_id,turn_id FROM app.chief_runs WHERE expires < clock_timestamp()
    ORDER BY expires LIMIT 16
$$;
REVOKE ALL ON FUNCTION app.expired_chief_runs() FROM PUBLIC;
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT,INSERT,UPDATE,DELETE ON app.chief_runs TO app_business;
        GRANT EXECUTE ON FUNCTION app.expired_chief_runs() TO app_business;
    END IF;
END $$;
