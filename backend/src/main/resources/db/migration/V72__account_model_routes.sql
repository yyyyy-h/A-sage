ALTER TABLE app.account_deepseek_keys
    DROP CONSTRAINT account_deepseek_keys_model_check,
    DROP CONSTRAINT account_deepseek_keys_pkey,
    ADD COLUMN base_url text NOT NULL DEFAULT 'https://api.deepseek.com',
    ADD COLUMN effort text NOT NULL DEFAULT '',
    ADD COLUMN selected boolean NOT NULL DEFAULT true,
    ADD PRIMARY KEY (owner_id,base_url);
CREATE UNIQUE INDEX account_selected_route ON app.account_deepseek_keys(owner_id) WHERE selected;
