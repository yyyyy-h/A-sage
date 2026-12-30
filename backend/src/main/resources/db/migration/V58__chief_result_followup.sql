DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'app_business') THEN
        GRANT UPDATE (answer, progress) ON app.chief_of_staff_turns TO app_business;
    END IF;
END $$;
