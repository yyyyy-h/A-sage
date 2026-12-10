CREATE TABLE app.chief_of_staff_turns (
    owner_id UUID NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    id UUID NOT NULL,
    question TEXT NOT NULL CHECK (char_length(question) BETWEEN 1 AND 4000),
    answer TEXT NOT NULL CHECK (char_length(answer) BETWEEN 1 AND 24000),
    suggestion_title TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (owner_id, id)
);

CREATE INDEX chief_of_staff_turns_order ON app.chief_of_staff_turns (owner_id, created_at, id);
ALTER TABLE app.chief_of_staff_turns ENABLE ROW LEVEL SECURITY;
CREATE POLICY chief_of_staff_turns_owner ON app.chief_of_staff_turns
    USING (owner_id = nullif(current_setting('app.uid', true), '')::uuid)
    WITH CHECK (owner_id = nullif(current_setting('app.uid', true), '')::uuid);

DO $$ BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_business') THEN
        GRANT SELECT, INSERT ON app.chief_of_staff_turns TO app_business;
    END IF;
END $$;
