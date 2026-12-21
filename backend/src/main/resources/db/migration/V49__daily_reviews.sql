CREATE TABLE app.daily_reviews (
    owner_id uuid REFERENCES app.users(id) ON DELETE CASCADE,
    day date NOT NULL, due timestamptz NOT NULL, attempts int NOT NULL DEFAULT 0,
    lease uuid, result text, evidence text, dismissed boolean NOT NULL DEFAULT false,
    PRIMARY KEY(owner_id,day)
);
ALTER TABLE app.daily_reviews ENABLE ROW LEVEL SECURITY;
CREATE POLICY daily_reviews_owner ON app.daily_reviews
 USING(owner_id=nullif(current_setting('app.uid',true),'')::uuid);
CREATE INDEX daily_reviews_due ON app.daily_reviews(due) WHERE result IS NULL AND NOT dismissed;

CREATE FUNCTION app.invalidate_review() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  uid uuid;
  target date;
  zone_name text := coalesce(nullif(current_setting('app.review_zone',true),''),'Asia/Shanghai');
BEGIN
  IF TG_TABLE_NAME='planning_settings' THEN
    IF TG_OP='DELETE' THEN uid:=OLD.owner_id; target:=substring(OLD.key from 8)::date;
    ELSE uid:=NEW.owner_id; target:=substring(NEW.key from 8)::date; END IF;
    UPDATE app.daily_reviews SET lease=NULL,result=NULL,evidence=NULL,attempts=0,
      due=greatest(due,now()+interval '5 minutes') WHERE owner_id=uid AND day=target;
    RETURN NULL;
  END IF;
  uid:=OLD.owner_id;
  target:=OLD.starts_at::date;
  IF TG_OP='DELETE' THEN
    IF OLD.outcome IS NULL THEN RETURN NULL; END IF;
  ELSIF (OLD.outcome,OLD.actual_minutes) IS NOT DISTINCT FROM (NEW.outcome,NEW.actual_minutes) THEN
    RETURN NULL;
  END IF;
  -- Only queue days with remaining explicit feedback, including after a correction.
  IF EXISTS(SELECT 1 FROM app.workspace_events WHERE owner_id=uid AND starts_at>=target
      AND starts_at<target+1 AND outcome IS NOT NULL) THEN
    INSERT INTO app.daily_reviews(owner_id,day,due)
      VALUES(uid,target,greatest(((target+1)+time '00:10') AT TIME ZONE zone_name,now()+interval '5 minutes'))
      ON CONFLICT(owner_id,day) DO UPDATE SET due=excluded.due,lease=NULL,result=NULL,evidence=NULL,attempts=0;
  ELSE
    DELETE FROM app.daily_reviews WHERE owner_id=uid AND day=target;
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER daily_feedback AFTER UPDATE OR DELETE ON app.workspace_events
 FOR EACH ROW EXECUTE FUNCTION app.invalidate_review();
CREATE TRIGGER daily_energy AFTER INSERT OR UPDATE ON app.planning_settings
 FOR EACH ROW WHEN (NEW.key LIKE 'energy:%') EXECUTE FUNCTION app.invalidate_review();
CREATE TRIGGER daily_energy_removed AFTER DELETE ON app.planning_settings
 FOR EACH ROW WHEN (OLD.key LIKE 'energy:%') EXECUTE FUNCTION app.invalidate_review();

CREATE FUNCTION app.claim_daily_review()
RETURNS TABLE(owner_id uuid, day date, lease uuid)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog AS $$
  WITH candidate AS (
    SELECT r.owner_id,r.day FROM app.daily_reviews r
    WHERE NOT r.dismissed AND r.result IS NULL AND r.due<=now() AND r.attempts<3
      AND r.day>=current_date-30
    ORDER BY r.due LIMIT 1 FOR UPDATE SKIP LOCKED
  )
  UPDATE app.daily_reviews r SET lease=gen_random_uuid(),attempts=r.attempts+1,due=now()+interval '10 minutes'
    FROM candidate c WHERE (r.owner_id,r.day)=(c.owner_id,c.day)
    RETURNING r.owner_id,r.day,r.lease;
$$;
REVOKE ALL ON FUNCTION app.claim_daily_review() FROM PUBLIC;
DO $$ BEGIN
 IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_business') THEN
   GRANT SELECT,INSERT,UPDATE,DELETE ON app.daily_reviews TO app_business;
   GRANT EXECUTE ON FUNCTION app.claim_daily_review() TO app_business;
 END IF;
END $$;
