-- Одноразовый переход к приложению кошелька. Ссылка не подтверждает и не подписывает перевод.
CREATE TABLE payout_wallet_ticket (
    transaction_id BIGINT PRIMARY KEY REFERENCES wallet_transaction(id) ON DELETE CASCADE,
    token UUID NOT NULL UNIQUE,
    user_id BIGINT NOT NULL REFERENCES users(id),
    chat_id BIGINT NOT NULL,
    claimed_at TIMESTAMPTZ NOT NULL,
    issued_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
