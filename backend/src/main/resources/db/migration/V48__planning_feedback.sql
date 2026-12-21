ALTER TABLE app.workspace_events
  ADD COLUMN outcome text CHECK (outcome IN ('done','missed','postponed')),
  ADD COLUMN actual_minutes int CHECK (actual_minutes BETWEEN 1 AND 1440),
  ADD COLUMN feedback_version uuid NOT NULL DEFAULT gen_random_uuid();

CREATE TABLE app.planning_settings (
  owner_id uuid REFERENCES app.users(id) ON DELETE CASCADE,
  key text NOT NULL, value text NOT NULL, PRIMARY KEY(owner_id,key)
);
CREATE TABLE app.planning_history (
  owner_id uuid NOT NULL REFERENCES app.users(id) ON DELETE CASCADE,
  recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  day date NOT NULL, kind text NOT NULL, snapshot jsonb NOT NULL
);
CREATE INDEX planning_history_days ON app.planning_history(owner_id,day,recorded_at);
ALTER TABLE app.planning_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.planning_settings ENABLE ROW LEVEL SECURITY;
CREATE POLICY planning_history_owner ON app.planning_history
 USING(owner_id=nullif(current_setting('app.uid',true),'')::uuid);
CREATE POLICY planning_settings_owner ON app.planning_settings
 USING(owner_id=nullif(current_setting('app.uid',true),'')::uuid);
DO $$ BEGIN
 IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_business') THEN
  GRANT SELECT,INSERT,UPDATE,DELETE ON app.planning_settings TO app_business;
  GRANT SELECT,INSERT,DELETE ON app.planning_history TO app_business;
 END IF;
END $$;

CREATE FUNCTION app.record_planning_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_TABLE_NAME='chief_day_plans' THEN
   INSERT INTO app.planning_history VALUES(NEW.owner_id,clock_timestamp(),NEW.day,
     CASE WHEN NEW.applied THEN 'applied' ELSE 'draft' END,to_jsonb(NEW)-'owner_id');
 ELSE
   IF (OLD.starts_at,OLD.ends_at,OLD.title,OLD.all_day) IS DISTINCT FROM
      (NEW.starts_at,NEW.ends_at,NEW.title,NEW.all_day) THEN
     INSERT INTO app.planning_history VALUES(NEW.owner_id,clock_timestamp(),OLD.starts_at::date,'edit',
       jsonb_build_object('id',OLD.id,'title',OLD.title,'before',OLD.starts_at,'after',NEW.starts_at,
         'oldEnd',OLD.ends_at,'newEnd',NEW.ends_at,'outcome',OLD.outcome));
     NEW.outcome := NULL;
     NEW.actual_minutes := NULL;
   END IF;
   NEW.feedback_version := gen_random_uuid();
 END IF;
 DELETE FROM app.planning_history WHERE owner_id=NEW.owner_id AND recorded_at < now()-interval '90 days';
 RETURN NEW;
END $$;
CREATE TRIGGER planning_versions AFTER INSERT OR UPDATE ON app.chief_day_plans
 FOR EACH ROW EXECUTE FUNCTION app.record_planning_change();
CREATE TRIGGER event_versions BEFORE UPDATE ON app.workspace_events
 FOR EACH ROW EXECUTE FUNCTION app.record_planning_change();
