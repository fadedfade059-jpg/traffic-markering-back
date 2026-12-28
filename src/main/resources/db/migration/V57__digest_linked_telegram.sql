-- NULL сохраняет прежнюю подписку, которую пользователь подтвердил на сайте вручную.
-- Автоподписка действует только в рамках одной привязки Telegram к учётной записи.
ALTER TABLE moderation_digest ADD COLUMN linked_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_digest_auto_confirmed CHECK (linked_at IS NULL OR confirmed_at IS NOT NULL);
