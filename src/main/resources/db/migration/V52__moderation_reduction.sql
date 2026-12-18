ALTER TABLE moderation_assignment
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN reduction_prompt_id BIGINT,
    ADD COLUMN reduction_reply_id BIGINT,
    ADD COLUMN payout_reduction_percent INTEGER CHECK (payout_reduction_percent BETWEEN 1 AND 99);
