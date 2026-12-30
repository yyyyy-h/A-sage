CREATE TABLE app.dimension_insight (
    owner_id uuid NOT NULL REFERENCES app.users ON DELETE CASCADE,
    dimension text NOT NULL,
    fingerprint text NOT NULL,
    findings jsonb NOT NULL,
    written_at timestamptz NOT NULL,
    PRIMARY KEY (owner_id, dimension)
);
ALTER TABLE app.dimension_insight ENABLE ROW LEVEL SECURITY;
CREATE POLICY dimension_owner ON app.dimension_insight
    USING (owner_id = nullif(current_setting('app.uid',true),'')::uuid);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT,INSERT,UPDATE,DELETE ON app.dimension_insight TO app_business;
    END IF;
END $$;
