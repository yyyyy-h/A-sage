-- NULL denotes unlabelled legacy data. An empty array explicitly abstains.
ALTER TABLE app.user_memory ADD COLUMN dimensions jsonb
    CHECK (jsonb_typeof(dimensions)='array' AND jsonb_array_length(dimensions)<=2
        AND dimensions <@ '["circumstances","goals","decisions","emotions","habits","communication","relationships"]'::jsonb);
