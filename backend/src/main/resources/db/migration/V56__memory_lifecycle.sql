-- NULL provenance is intentional: legacy confirmed rows mix explicit and automatic decisions.
ALTER TABLE app.user_memory
    ADD COLUMN confirmation_source text CHECK (confirmation_source IN ('user','dialogue','note')),
    ADD COLUMN replaced_by uuid,
    ADD COLUMN replaced_at timestamptz,
    ADD CONSTRAINT memory_replacement CHECK (
        (replaced_by IS NULL AND replaced_at IS NULL) OR
        (replaced_by IS NOT NULL AND replaced_by <> id AND replaced_at IS NOT NULL
            AND state = 'confirmed' AND profile_topic IS NOT NULL));
-- No ON DELETE SET NULL: losing the successor must never reactivate an older judgement.
CREATE INDEX memory_replacement_history ON app.user_memory(owner_id, profile_topic, replaced_at DESC)
    WHERE replaced_by IS NOT NULL;
