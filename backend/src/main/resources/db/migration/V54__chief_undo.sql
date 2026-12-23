-- Capture only writes made inside a chief chat command. Cascading task links
-- are part of the same command and must be restored with the task.
CREATE TABLE app.chief_changes (
    seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES app.users ON DELETE CASCADE,
    turn_id uuid NOT NULL,
    entity text NOT NULL,
    prior jsonb,
    saved jsonb,
    FOREIGN KEY(owner_id,turn_id) REFERENCES app.chief_of_staff_turns ON DELETE CASCADE
        DEFERRABLE INITIALLY DEFERRED
);
CREATE INDEX chief_changes_turn ON app.chief_changes(owner_id, turn_id, seq);
ALTER TABLE app.chief_changes ENABLE ROW LEVEL SECURITY;
CREATE POLICY chief_changes_owner ON app.chief_changes
 USING(owner_id=nullif(current_setting('app.uid',true),'')::uuid);
DO $$ BEGIN
 IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_business') THEN
  GRANT SELECT,INSERT,DELETE ON app.chief_changes TO app_business;
  GRANT DELETE ON app.chief_day_plans TO app_business;
 END IF;
END $$;

CREATE FUNCTION app.capture_chief_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE command uuid := nullif(current_setting('app.chief_command',true),'')::uuid;
BEGIN
 IF command IS NOT NULL AND OLD IS DISTINCT FROM NEW THEN
   INSERT INTO app.chief_changes(owner_id,turn_id,entity,prior,saved)
   VALUES(coalesce(NEW.owner_id,OLD.owner_id),command,TG_TABLE_NAME,to_jsonb(OLD),to_jsonb(NEW));
 END IF;
 RETURN NULL;
END $$;
CREATE TRIGGER chief_event_change AFTER INSERT OR UPDATE OR DELETE ON app.workspace_events
 FOR EACH ROW EXECUTE FUNCTION app.capture_chief_change();
CREATE TRIGGER chief_task_change AFTER INSERT OR UPDATE OR DELETE ON app.workspace_tasks
 FOR EACH ROW EXECUTE FUNCTION app.capture_chief_change();
CREATE TRIGGER chief_goal_link AFTER DELETE ON app.weekly_goal_tasks
 FOR EACH ROW EXECUTE FUNCTION app.capture_chief_change();
CREATE TRIGGER chief_plan_change AFTER INSERT OR UPDATE ON app.chief_day_plans
 FOR EACH ROW EXECUTE FUNCTION app.capture_chief_change();

CREATE FUNCTION app.undo_chief(uid uuid, command uuid) RETURNS integer LANGUAGE plpgsql AS $$
DECLARE
 c app.chief_changes%ROWTYPE;
 k jsonb;
 item uuid;
 changed integer := 0;
 current_row jsonb;
BEGIN
 FOR c IN SELECT * FROM app.chief_changes WHERE owner_id=uid AND turn_id=command
          ORDER BY (entity='workspace_tasks' AND saved IS NULL) DESC, seq DESC FOR UPDATE LOOP
   k := coalesce(c.saved,c.prior);
   item := (k->>'id')::uuid;
   CASE c.entity
   WHEN 'workspace_tasks' THEN
     SELECT to_jsonb(t) INTO current_row FROM app.workspace_tasks t WHERE owner_id=uid AND id=item FOR UPDATE;
     IF current_row IS DISTINCT FROM c.saved THEN RETURN -1; END IF;
     IF c.prior IS NULL THEN
       IF EXISTS(SELECT FROM app.workspace_events WHERE owner_id=uid AND task_id=item)
          OR EXISTS(SELECT FROM app.weekly_goal_tasks WHERE owner_id=uid AND task_id=item) THEN RETURN -1; END IF;
       DELETE FROM app.workspace_tasks WHERE owner_id=uid AND id=item;
     ELSIF c.saved IS NULL THEN
       INSERT INTO app.workspace_tasks SELECT * FROM jsonb_populate_record(null::app.workspace_tasks,c.prior);
     ELSE
       UPDATE app.workspace_tasks t SET title=p.title,description=p.description,status=p.status,
          due_on=p.due_on,estimated_minutes=p.estimated_minutes
          FROM jsonb_populate_record(null::app.workspace_tasks,c.prior) p WHERE t.owner_id=uid AND t.id=item;
     END IF;
   WHEN 'workspace_events' THEN
     SELECT to_jsonb(e) INTO current_row FROM app.workspace_events e WHERE owner_id=uid AND id=item FOR UPDATE;
     IF current_row IS DISTINCT FROM c.saved THEN RETURN -1; END IF;
     IF c.saved IS NOT NULL THEN DELETE FROM app.workspace_events WHERE owner_id=uid AND id=item; END IF;
     IF c.prior IS NOT NULL THEN
       INSERT INTO app.workspace_events SELECT * FROM jsonb_populate_record(null::app.workspace_events,c.prior);
     END IF;
   WHEN 'weekly_goal_tasks' THEN
     INSERT INTO app.weekly_goal_tasks SELECT * FROM jsonb_populate_record(null::app.weekly_goal_tasks,c.prior);
   WHEN 'chief_day_plans' THEN
     SELECT to_jsonb(p) INTO current_row FROM app.chief_day_plans p
       WHERE owner_id=uid AND day=(k->>'day')::date FOR UPDATE;
     IF current_row IS DISTINCT FROM c.saved THEN RETURN -1; END IF;
     DELETE FROM app.chief_day_plans WHERE owner_id=uid AND day=(k->>'day')::date;
     IF c.prior IS NOT NULL THEN
       INSERT INTO app.chief_day_plans SELECT * FROM jsonb_populate_record(null::app.chief_day_plans,c.prior);
     END IF;
   END CASE;
   changed := changed + 1;
 END LOOP;
 DELETE FROM app.chief_changes WHERE owner_id=uid AND turn_id=command;
 RETURN changed;
EXCEPTION WHEN foreign_key_violation OR unique_violation THEN RETURN -1;
END $$;
