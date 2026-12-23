-- Переданный лимит остаётся внутри объявления. На свободный баланс нового владельца
-- можно вернуть только его последующее увеличение сверх этого лимита.
ALTER TABLE campaign
    ADD COLUMN handed_off boolean NOT NULL DEFAULT false,
    ADD COLUMN transferred_budget_kopecks bigint NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_campaign_transferred_budget CHECK (
        transferred_budget_kopecks >= 0
        AND (transferred_budget_kopecks = 0 OR
             (handed_off AND transferred_budget_kopecks <= coalesce(budget_kopecks, 0)))
    );

-- Проводки остаются у исходных плательщиков. Здесь фиксируется только смена владельца.
CREATE TABLE campaign_handoff (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    campaign_id uuid NOT NULL REFERENCES campaign(id) ON DELETE RESTRICT,
    campaign_version bigint NOT NULL,
    actor_id bigint NOT NULL REFERENCES users(id),
    previous_owner_id bigint NOT NULL REFERENCES users(id),
    recipient_id bigint NOT NULL REFERENCES users(id),
    budget_kopecks bigint NOT NULL CHECK (budget_kopecks >= 0),
    spent_kopecks bigint NOT NULL CHECK (spent_kopecks >= 0),
    applications_count integer NOT NULL CHECK (applications_count >= 0),
    status varchar(32) NOT NULL,
    transferred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (campaign_id, campaign_version),
    CHECK (previous_owner_id <> recipient_id)
);
