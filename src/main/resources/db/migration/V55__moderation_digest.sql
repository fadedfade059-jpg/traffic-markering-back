-- Подписка аналитики не даёт прав модератора, и наоборот. Сайт подтверждает именно тот
-- личный чат, который первым открыл одноразовое приглашение. Новая ссылка меняет id.
CREATE TABLE moderation_digest (
    user_id         BIGINT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    id              UUID NOT NULL UNIQUE,
    invite_hash     BYTEA UNIQUE,
    expires_at      TIMESTAMPTZ,
    telegram_id     BIGINT CHECK (telegram_id > 0),
    recipient       VARCHAR(96),
    confirmed_at    TIMESTAMPTZ,
    report_day      DATE,
    attempts        INTEGER NOT NULL DEFAULT 0,
    retry_at        TIMESTAMPTZ,
    CHECK ((telegram_id IS NULL) = (recipient IS NULL)),
    CHECK ((telegram_id IS NULL) = (invite_hash IS NOT NULL)),
    CHECK ((confirmed_at IS NULL) = (expires_at IS NOT NULL)),
    CHECK (confirmed_at IS NULL OR telegram_id IS NOT NULL)
);

CREATE UNIQUE INDEX uq_digest_confirmed_chat ON moderation_digest (telegram_id)
    WHERE confirmed_at IS NOT NULL;
