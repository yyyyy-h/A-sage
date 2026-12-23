ALTER TABLE app.chief_of_staff_turns ADD COLUMN attachments jsonb NOT NULL DEFAULT '[]'::jsonb;
