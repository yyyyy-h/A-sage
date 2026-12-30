-- Source identity only. The original text remains under the source's access policy.
CREATE TABLE app.profile_message_ids (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id uuid NOT NULL REFERENCES app.users ON DELETE CASCADE,
    dialogue_id uuid UNIQUE REFERENCES app.conversation_messages ON DELETE CASCADE,
    chief_id uuid,
    answer_length integer,
    FOREIGN KEY (owner_id,chief_id) REFERENCES app.chief_of_staff_turns(owner_id,id) ON DELETE CASCADE,
    UNIQUE(owner_id,chief_id),
    CHECK ((dialogue_id IS NOT NULL AND id=dialogue_id AND chief_id IS NULL AND answer_length IS NULL)
        OR (dialogue_id IS NULL AND chief_id IS NOT NULL AND answer_length IS NOT NULL AND answer_length >= 2))
);
INSERT INTO app.profile_message_ids(id,owner_id,dialogue_id)
SELECT id,owner_id,id FROM app.conversation_messages WHERE role='you';

ALTER TABLE app.profile_message_ids ENABLE ROW LEVEL SECURITY;
CREATE POLICY profile_message_owner ON app.profile_message_ids
    USING (owner_id = nullif(current_setting('app.uid',true),'')::uuid);
CREATE FUNCTION app.register_dialogue_profile_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO app.profile_message_ids(id,owner_id,dialogue_id) VALUES(NEW.id,NEW.owner_id,NEW.id);
    RETURN NEW;
END;
$$;
CREATE TRIGGER register_dialogue_profile_source AFTER INSERT ON app.conversation_messages
FOR EACH ROW WHEN (NEW.role='you') EXECUTE FUNCTION app.register_dialogue_profile_source();

ALTER TABLE app.dialogue_profile_jobs DROP CONSTRAINT dialogue_profile_jobs_message_id_fkey,
    ADD FOREIGN KEY(message_id) REFERENCES app.profile_message_ids(id) ON DELETE CASCADE;
ALTER TABLE app.user_memory DROP CONSTRAINT user_memory_source_message_id_fkey,
    ADD FOREIGN KEY(source_message_id) REFERENCES app.profile_message_ids(id) ON DELETE SET NULL;

CREATE VIEW app.profile_messages WITH (security_invoker=true) AS
SELECT m.id,m.owner_id,m.conversation_id,m.created_at,m.content,m.role,m.meta
FROM app.conversation_messages m
UNION ALL
SELECT p.id,p.owner_id,NULL::uuid,t.created_at,right(t.question,p.answer_length),'you','{}'::jsonb
FROM app.profile_message_ids p JOIN app.chief_memory_evidence t
    ON (t.owner_id,t.id)=(p.owner_id,p.chief_id);

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='app_business') THEN
        GRANT SELECT,INSERT ON app.profile_message_ids TO app_business;
        GRANT SELECT ON app.profile_messages TO app_business;
    END IF;
END $$;
