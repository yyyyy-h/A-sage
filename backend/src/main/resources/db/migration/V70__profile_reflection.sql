CREATE TABLE app.profile_reflection (
    owner_id uuid PRIMARY KEY REFERENCES app.users ON DELETE CASCADE,
    enabled boolean NOT NULL DEFAULT false,
    due timestamptz NOT NULL DEFAULT now(),
    lease uuid, lease_until timestamptz,
    fingerprint text, checked_at timestamptz, failed boolean NOT NULL DEFAULT false
);
CREATE TABLE app.profile_counterexamples (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id uuid NOT NULL REFERENCES app.users ON DELETE CASCADE,
    earlier uuid NOT NULL REFERENCES app.user_memory ON DELETE CASCADE,
    later uuid NOT NULL REFERENCES app.user_memory ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('change','boundary')),
    dismissed boolean NOT NULL DEFAULT false,
    UNIQUE(owner_id, earlier, later), CHECK (earlier<>later)
);
ALTER TABLE app.profile_reflection ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.profile_counterexamples ENABLE ROW LEVEL SECURITY;
CREATE POLICY reflection_owner ON app.profile_reflection USING (owner_id=nullif(current_setting('app.uid',true),'')::uuid);
CREATE POLICY counterexamples_owner ON app.profile_counterexamples USING (owner_id=nullif(current_setting('app.uid',true),'')::uuid);

CREATE FUNCTION app.clear_profile_comparisons() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM app.profile_counterexamples WHERE owner_id=OLD.owner_id AND (earlier=OLD.id OR later=OLD.id);
    RETURN NEW;
END $$;
CREATE TRIGGER profile_comparison_revision AFTER UPDATE OF content,state,source_message_id,note_revision,profile_evidence,replaced_by,observed_on ON app.user_memory
FOR EACH ROW EXECUTE FUNCTION app.clear_profile_comparisons();

CREATE FUNCTION app.claim_profile_reflection() RETURNS TABLE(uid uuid, token uuid)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog AS $$
    WITH next AS (
        SELECT owner_id FROM app.profile_reflection WHERE enabled AND due<=now()
            AND (lease_until IS NULL OR lease_until<=now())
        ORDER BY due LIMIT 1 FOR UPDATE SKIP LOCKED
    )
    UPDATE app.profile_reflection r SET lease=gen_random_uuid(),lease_until=now()+interval '10 minutes'
    FROM next WHERE r.owner_id=next.owner_id RETURNING r.owner_id,r.lease;
$$;
REVOKE ALL ON FUNCTION app.claim_profile_reflection() FROM PUBLIC;
DO $$ BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT,INSERT,UPDATE,DELETE ON app.profile_reflection,app.profile_counterexamples TO app_business;
        GRANT EXECUTE ON FUNCTION app.claim_profile_reflection() TO app_business;
    END IF;
END $$;
