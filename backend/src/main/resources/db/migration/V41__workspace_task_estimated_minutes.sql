ALTER TABLE app.workspace_tasks
    ADD COLUMN estimated_minutes INTEGER CHECK (estimated_minutes > 0);
