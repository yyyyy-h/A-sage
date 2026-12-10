CREATE TABLE app.chief_day_plans (
    owner_id UUID NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    day DATE NOT NULL,
    revision UUID NOT NULL,
    contents JSONB NOT NULL,
    applied BOOLEAN NOT NULL DEFAULT false,
    PRIMARY KEY (owner_id, day)
);

ALTER TABLE app.chief_day_plans ENABLE ROW LEVEL SECURITY;
CREATE POLICY chief_day_plans_owner ON app.chief_day_plans
    USING (owner_id = nullif(current_setting('app.uid', true), '')::uuid)
    WITH CHECK (owner_id = nullif(current_setting('app.uid', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_business') THEN
        GRANT SELECT, INSERT, UPDATE ON app.chief_day_plans TO app_business;
    END IF;
END $$;
