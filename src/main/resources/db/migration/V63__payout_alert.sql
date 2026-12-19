-- Одно состояние доставки на заявку и получателя. Время следующей попытки
-- во время отправки служит сроком аренды, после успешной доставки равно NULL.
CREATE TABLE payout_alert (
    transaction_id BIGINT NOT NULL REFERENCES wallet_transaction (id) ON DELETE CASCADE,
    user_id        BIGINT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    telegram_id    BIGINT NOT NULL CHECK (telegram_id > 0),
    stage          SMALLINT NOT NULL CHECK (stage BETWEEN 0 AND 3),
    attempts       INTEGER NOT NULL CHECK (attempts > 0),
    lease          UUID,
    retry_at       TIMESTAMPTZ,
    PRIMARY KEY (transaction_id, user_id)
);
