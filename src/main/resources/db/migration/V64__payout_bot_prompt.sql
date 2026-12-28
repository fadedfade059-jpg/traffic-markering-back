-- Один активный запрос чека на выплату. Привязан к конкретному взятию в работу.
CREATE TABLE payout_bot_prompt (
    transaction_id BIGINT PRIMARY KEY REFERENCES wallet_transaction(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES users(id),
    chat_id BIGINT NOT NULL,
    message_id BIGINT NOT NULL,
    claimed_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    confirmation UUID UNIQUE,
    tx_id VARCHAR(255),
    proof_key VARCHAR(512),
    UNIQUE(chat_id, message_id)
);
