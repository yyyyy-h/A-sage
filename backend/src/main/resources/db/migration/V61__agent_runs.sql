DROP FUNCTION app.expired_chief_runs();
ALTER TABLE app.chief_runs RENAME TO agent_runs;
ALTER TABLE app.agent_runs ADD COLUMN kind text NOT NULL DEFAULT 'chief';
ALTER TABLE app.agent_runs ALTER COLUMN kind DROP DEFAULT;
ALTER TABLE app.agent_runs DROP CONSTRAINT chief_runs_pkey;
ALTER TABLE app.agent_runs ADD PRIMARY KEY(owner_id,kind,turn_id);
CREATE UNIQUE INDEX agent_runs_chief_owner ON app.agent_runs(owner_id) WHERE kind='chief';
ALTER INDEX app.chief_runs_expiry RENAME TO agent_runs_expiry;
ALTER POLICY chief_runs_owner ON app.agent_runs RENAME TO agent_runs_owner;

CREATE FUNCTION app.expired_agent_runs() RETURNS TABLE(uid uuid, turn uuid, kind text)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog AS $$
    SELECT owner_id,turn_id,kind FROM app.agent_runs WHERE expires < clock_timestamp()
    ORDER BY expires LIMIT 16
$$;
REVOKE ALL ON FUNCTION app.expired_agent_runs() FROM PUBLIC;
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT,INSERT,UPDATE,DELETE ON app.agent_runs TO app_business;
        GRANT EXECUTE ON FUNCTION app.expired_agent_runs() TO app_business;
    END IF;
END $$;
