CREATE TABLE app.weekly_goals (
    owner_id UUID REFERENCES app.users(id) ON DELETE CASCADE,
    week_start DATE NOT NULL CHECK (extract(isodow from week_start)=1),
    id UUID NOT NULL,
    title TEXT NOT NULL CHECK (char_length(trim(title)) BETWEEN 1 AND 120),
    budget INTEGER CHECK (budget BETWEEN 1 AND 10080),
    completed BOOLEAN NOT NULL DEFAULT false,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(owner_id,week_start,id)
);
CREATE TABLE app.weekly_goal_tasks (
    owner_id UUID NOT NULL,
    week_start DATE NOT NULL,
    goal_id UUID NOT NULL,
    task_id UUID NOT NULL,
    PRIMARY KEY(owner_id,week_start,task_id),
    FOREIGN KEY(owner_id,week_start,goal_id) REFERENCES app.weekly_goals ON DELETE CASCADE,
    FOREIGN KEY(task_id,owner_id) REFERENCES app.workspace_tasks(id,owner_id) ON DELETE CASCADE
);
ALTER TABLE app.weekly_goals ENABLE ROW LEVEL SECURITY;
ALTER TABLE app.weekly_goal_tasks ENABLE ROW LEVEL SECURITY;
CREATE POLICY weekly_goals_owner ON app.weekly_goals
 USING(owner_id=nullif(current_setting('app.uid',true),'')::uuid);
CREATE POLICY weekly_goal_tasks_owner ON app.weekly_goal_tasks
 USING(owner_id=nullif(current_setting('app.uid',true),'')::uuid);
DO $$ BEGIN
 IF EXISTS (SELECT FROM pg_roles WHERE rolname='app_business') THEN
  GRANT SELECT, INSERT, UPDATE, DELETE ON app.weekly_goals,app.weekly_goal_tasks TO app_business;
 END IF;
END $$;
