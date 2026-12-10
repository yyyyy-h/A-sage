CREATE TABLE app.dialogue_profile_jobs (
    message_id UUID PRIMARY KEY REFERENCES app.conversation_messages(id) ON DELETE CASCADE,
    owner_id UUID NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
    observed_on DATE NOT NULL,
    queued_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    next_attempt TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    lease_id UUID,
    lease_until TIMESTAMPTZ,
    attempts INTEGER NOT NULL DEFAULT 0,
    outcome TEXT NOT NULL DEFAULT 'pending'
        CHECK (outcome IN ('pending', 'saved', 'empty', 'filtered', 'unapplied', 'skipped', 'failed')),
    diagnostics JSONB NOT NULL DEFAULT '{}'::jsonb,
    failure_code TEXT,
    finished_at TIMESTAMPTZ
);

CREATE INDEX dialogue_profile_jobs_due ON app.dialogue_profile_jobs(next_attempt, message_id)
    WHERE outcome = 'pending';
CREATE INDEX dialogue_profile_jobs_owner_order ON app.dialogue_profile_jobs(owner_id, queued_at, message_id)
    WHERE outcome = 'pending';

ALTER TABLE app.dialogue_profile_jobs ENABLE ROW LEVEL SECURITY;
CREATE POLICY dialogue_profile_jobs_owner ON app.dialogue_profile_jobs
    USING (owner_id = nullif(current_setting('app.uid', true), '')::uuid)
    WITH CHECK (owner_id = nullif(current_setting('app.uid', true), '')::uuid);

CREATE FUNCTION app.claim_dialogue_profile()
RETURNS TABLE (message_id UUID, owner_id UUID, observed_on DATE, lease_id UUID, attempts INTEGER)
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog AS $$
    WITH due AS (
        SELECT candidate.message_id FROM app.dialogue_profile_jobs candidate
        WHERE candidate.outcome = 'pending' AND candidate.next_attempt <= clock_timestamp()
            AND (candidate.lease_until IS NULL OR candidate.lease_until <= clock_timestamp())
            AND NOT EXISTS (
                SELECT 1 FROM app.dialogue_profile_jobs earlier
                WHERE earlier.owner_id = candidate.owner_id AND earlier.outcome = 'pending'
                    AND (earlier.queued_at, earlier.message_id) < (candidate.queued_at, candidate.message_id)
            )
        ORDER BY candidate.next_attempt, candidate.message_id LIMIT 1 FOR UPDATE OF candidate SKIP LOCKED
    )
    UPDATE app.dialogue_profile_jobs job SET lease_id = gen_random_uuid(),
        lease_until = clock_timestamp() + interval '5 minutes', attempts = job.attempts + 1
    FROM due WHERE job.message_id = due.message_id
    RETURNING job.message_id, job.owner_id, job.observed_on, job.lease_id, job.attempts;
$$;

REVOKE ALL ON FUNCTION app.claim_dialogue_profile() FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_business') THEN
        GRANT SELECT, INSERT, UPDATE ON app.dialogue_profile_jobs TO app_business;
        GRANT EXECUTE ON FUNCTION app.claim_dialogue_profile() TO app_business;
    END IF;
END $$;
