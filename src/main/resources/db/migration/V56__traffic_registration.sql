-- До подтверждения email или решения в Telegram здесь может быть любой UUID из браузера.
-- Внешнего ключа для временных меток нет, чтобы неизвестная метка не мешала регистрации.
ALTER TABLE users ADD COLUMN pending_traffic_event_id UUID;
ALTER TABLE telegram_auth ADD COLUMN traffic_event_id UUID;

-- Роль фиксируется при регистрации. Один переход и одна учётка дают максимум одну конверсию.
CREATE TABLE traffic_registration (
    event_id UUID NOT NULL UNIQUE REFERENCES traffic_visit (event_id),
    user_id BIGINT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    role VARCHAR(32) NOT NULL CHECK (role IN ('CREATOR', 'CUSTOMER')),
    registered_at TIMESTAMPTZ NOT NULL,
    via_telegram BOOLEAN NOT NULL,
    returned_after_day BOOLEAN NOT NULL DEFAULT FALSE
);
