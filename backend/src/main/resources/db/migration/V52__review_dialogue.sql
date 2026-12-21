ALTER TABLE app.daily_reviews ADD COLUMN reflection text NOT NULL DEFAULT '',
 ADD COLUMN question text, ADD COLUMN question_id uuid;
CREATE OR REPLACE FUNCTION app.invalidate_review() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  uid uuid;
  target date;
  zone_name text := coalesce(nullif(current_setting('app.review_zone',true),''),'Asia/Shanghai');
BEGIN
  IF TG_TABLE_NAME='planning_settings' THEN
    IF TG_OP='DELETE' THEN uid:=OLD.owner_id; target:=substring(OLD.key from 8)::date;
    ELSE uid:=NEW.owner_id; target:=substring(NEW.key from 8)::date; END IF;
    UPDATE app.daily_reviews SET lease=NULL,question=null,question_id=null,result=NULL,evidence=NULL,attempts=0,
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
  IF EXISTS(SELECT 1 FROM app.daily_reviews WHERE owner_id=uid AND day=target AND reflection<>'') OR EXISTS(SELECT 1 FROM app.workspace_events WHERE owner_id=uid AND starts_at>=target
      AND starts_at<target+1 AND outcome IS NOT NULL) THEN
    INSERT INTO app.daily_reviews(owner_id,day,due)
      VALUES(uid,target,greatest(((target+1)+time '00:10') AT TIME ZONE zone_name,now()+interval '5 minutes'))
      ON CONFLICT(owner_id,day) DO UPDATE SET due=excluded.due,lease=NULL,question=null,question_id=null,result=NULL,evidence=NULL,attempts=0;
  ELSE
    DELETE FROM app.daily_reviews WHERE owner_id=uid AND day=target;
  END IF;
  RETURN NULL;
END $$;
