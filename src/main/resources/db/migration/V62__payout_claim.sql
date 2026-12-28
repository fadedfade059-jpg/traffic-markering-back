ALTER TABLE transfer ADD COLUMN claimed_by BIGINT REFERENCES users(id),
    ADD COLUMN claimed_at TIMESTAMPTZ,
    ADD CONSTRAINT payout_claim_pair CHECK ((claimed_by IS NULL) = (claimed_at IS NULL));
