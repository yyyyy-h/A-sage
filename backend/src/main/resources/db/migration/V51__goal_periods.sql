CREATE TABLE app.goal_periods (
  owner_id uuid REFERENCES app.users(id) ON DELETE CASCADE,
  id uuid NOT NULL,
  title text NOT NULL CHECK(char_length(trim(title)) BETWEEN 1 AND 120),
  kind text NOT NULL CHECK(kind IN ('stage','month')),
  starts date NOT NULL CHECK(extract(day FROM starts)=1),
  ends date NOT NULL CHECK(extract(day FROM ends)=1 AND ends>=starts),
  parent uuid,
  completed boolean NOT NULL DEFAULT false,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(owner_id,id),
  FOREIGN KEY(owner_id,parent) REFERENCES app.goal_periods(owner_id,id),
  CHECK((kind='month' AND starts=ends) OR (kind='stage' AND parent IS NULL))
);
CREATE TABLE app.goal_week_links (
  owner_id uuid NOT NULL, goal_id uuid NOT NULL, week_start date NOT NULL, weekly_id uuid NOT NULL,
  PRIMARY KEY(owner_id,week_start,weekly_id),
  FOREIGN KEY(owner_id,goal_id) REFERENCES app.goal_periods(owner_id,id) ON DELETE CASCADE,
  FOREIGN KEY(owner_id,week_start,weekly_id) REFERENCES app.weekly_goals(owner_id,week_start,id) ON DELETE CASCADE
);
ALTER TABLE app.goal_periods ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.goal_week_links ENABLE ROW LEVEL SECURITY;
CREATE POLICY goal_period_owner ON app.goal_periods USING(owner_id=nullif(current_setting('app.uid',true),'')::uuid);
CREATE POLICY goal_week_owner ON app.goal_week_links USING(owner_id=nullif(current_setting('app.uid',true),'')::uuid);
DO $$ BEGIN
 IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_business') THEN
  GRANT SELECT,INSERT,UPDATE,DELETE ON app.goal_periods,app.goal_week_links TO app_business;
 END IF;
END $$;
