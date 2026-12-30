ALTER TABLE app.dialogue_profile_jobs ADD COLUMN historical boolean NOT NULL DEFAULT false;

-- Older review turns have a composed display string. Require the exact saved question prefix.
CREATE VIEW app.profile_history_chief WITH (security_invoker=true) AS
SELECT t.owner_id,t.id,t.created_at,
    CASE WHEN r.evidence_id IS NULL THEN t.question
         ELSE substr(t.question, char_length(prefix.value)+1) END AS words
FROM app.chief_memory_evidence t
LEFT JOIN app.daily_reviews r ON r.owner_id=t.owner_id AND r.evidence_id=t.review_evidence_id
CROSS JOIN LATERAL (SELECT '【复盘追问 ' || r.day::text || '】' || r.question || chr(10) || '我的回答：' AS value) prefix
WHERE NOT EXISTS (SELECT 1 FROM app.profile_message_ids p WHERE p.owner_id=t.owner_id AND p.chief_id=t.id)
  AND t.question NOT LIKE '【复盘回应 %'
  AND (t.review_evidence_id IS NULL OR starts_with(t.question,prefix.value));

DO $$ BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT ON app.profile_history_chief TO app_business;
    END IF;
END $$;

CREATE OR REPLACE FUNCTION app.claim_dialogue_profile()
RETURNS TABLE (message_id UUID, owner_id UUID, observed_on DATE, lease_id UUID, attempts INTEGER)
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog AS $$
    WITH due AS (
        SELECT candidate.message_id FROM app.dialogue_profile_jobs candidate
        WHERE candidate.outcome = 'pending' AND candidate.next_attempt <= clock_timestamp()
            AND (candidate.lease_until IS NULL OR candidate.lease_until <= clock_timestamp())
            AND NOT EXISTS (
                SELECT 1 FROM app.dialogue_profile_jobs earlier
                WHERE earlier.owner_id = candidate.owner_id AND earlier.outcome = 'pending'
                    AND ((earlier.historical, earlier.queued_at, earlier.message_id)
                         < (candidate.historical, candidate.queued_at, candidate.message_id)
                         OR (earlier.message_id <> candidate.message_id AND earlier.lease_until > clock_timestamp()))
            )
        ORDER BY candidate.historical, candidate.next_attempt, candidate.message_id LIMIT 1 FOR UPDATE OF candidate SKIP LOCKED
    )
    UPDATE app.dialogue_profile_jobs job SET lease_id = gen_random_uuid(),
        lease_until = clock_timestamp() + interval '5 minutes', attempts = job.attempts + 1
    FROM due WHERE job.message_id = due.message_id
    RETURNING job.message_id, job.owner_id, job.observed_on, job.lease_id, job.attempts;
$$;
