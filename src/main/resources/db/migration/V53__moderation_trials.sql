-- Тест существует только в очереди Telegram. Реальный отклик и тест взаимоисключающие.
ALTER TABLE moderation_assignment
    ADD COLUMN trial_owner_id BIGINT,
    ADD COLUMN trial JSONB,
    ADD CONSTRAINT ck_moderation_trial CHECK (
        (trial IS NULL AND trial_owner_id IS NULL) OR
        (trial IS NOT NULL AND trial_owner_id IS NOT NULL AND application_id IS NULL)
    );

CREATE INDEX idx_moderation_trials_owner ON moderation_assignment (trial_owner_id, id DESC)
    WHERE trial_owner_id IS NOT NULL;
