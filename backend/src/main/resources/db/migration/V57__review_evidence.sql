ALTER TABLE app.daily_reviews ADD COLUMN evidence_id uuid NOT NULL DEFAULT gen_random_uuid();
CREATE UNIQUE INDEX daily_review_evidence ON app.daily_reviews(owner_id, evidence_id);
ALTER TABLE app.chief_of_staff_turns ADD COLUMN review_evidence_id uuid;

-- Reopening the day must not restore previously revoked answers.
CREATE FUNCTION app.rotate_review_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.evidence_id := gen_random_uuid();
    RETURN NEW;
END;
$$;
CREATE TRIGGER rotate_review_evidence BEFORE UPDATE ON app.daily_reviews
FOR EACH ROW WHEN ((NEW.dismissed AND NOT OLD.dismissed) OR NEW.reflection IS DISTINCT FROM OLD.reflection)
EXECUTE FUNCTION app.rotate_review_evidence();

-- Unlinked legacy answers remain visible only in chat history.
CREATE VIEW app.chief_memory_evidence WITH (security_invoker=true) AS
SELECT t.* FROM app.chief_of_staff_turns t
WHERE (t.review_evidence_id IS NULL AND t.question NOT LIKE '【复盘追问 %')
   OR EXISTS (SELECT 1 FROM app.daily_reviews r
              WHERE r.owner_id=t.owner_id AND r.evidence_id=t.review_evidence_id AND NOT r.dismissed);
DO $$ BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT ON app.chief_memory_evidence TO app_business;
    END IF;
END $$;
