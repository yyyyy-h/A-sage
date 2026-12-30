CREATE TABLE app.portrait_letter (
    owner_id uuid PRIMARY KEY REFERENCES app.users ON DELETE CASCADE,
    sources jsonb NOT NULL,
    paragraphs jsonb NOT NULL,
    written_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE app.portrait_letter ENABLE ROW LEVEL SECURITY;
CREATE POLICY portrait_letter_owner ON app.portrait_letter
    USING (owner_id = nullif(current_setting('app.uid',true),'')::uuid);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT,INSERT,UPDATE,DELETE ON app.portrait_letter TO app_business;
    END IF;
END $$;
