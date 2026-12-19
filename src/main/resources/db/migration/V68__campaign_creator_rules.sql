-- Описание старых офферов и внутренняя памятка остаются в campaign без изменений.
CREATE TABLE campaign_creator_rule (
    campaign_id UUID NOT NULL REFERENCES campaign(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK (position >= 0 AND position < 20),
    rule_text VARCHAR(300) NOT NULL CHECK (btrim(rule_text) <> ''),
    PRIMARY KEY (campaign_id, position)
);
