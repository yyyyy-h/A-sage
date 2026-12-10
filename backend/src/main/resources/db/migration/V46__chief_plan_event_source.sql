ALTER TABLE app.workspace_events ADD COLUMN chief_plan_day DATE;

-- An older draft may have replaced the applied revision. Only backfill exact,
-- unique matches against a revision that is still recorded as applied.
WITH matches AS (
    SELECT e.id, p.day, count(*) OVER (
        PARTITION BY p.owner_id, p.day, e.title, e.starts_at, e.ends_at, e.description, e.task_id
    ) AS candidates
    FROM app.chief_day_plans p
    CROSS JOIN LATERAL jsonb_array_elements(p.contents->'blocks') AS b(block)
    JOIN app.workspace_events e ON e.owner_id = p.owner_id
        AND NOT e.all_day
        AND e.starts_at = p.day + (b.block->>'start')::time
        AND e.ends_at = p.day + (b.block->>'end')::time
        AND e.title = b.block->>'title'
        AND e.description = coalesce(b.block->>'reason', '')
        AND e.task_id IS NOT DISTINCT FROM (b.block->>'taskId')::uuid
    WHERE p.applied AND b.block->>'kind' = 'task'
)
UPDATE app.workspace_events e SET chief_plan_day = matches.day
FROM matches WHERE e.id = matches.id AND matches.candidates = 1;
