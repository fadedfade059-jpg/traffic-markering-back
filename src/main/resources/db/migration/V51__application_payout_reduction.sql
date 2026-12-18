ALTER TABLE application
    ADD COLUMN payout_reduction_percent INTEGER,
    ADD COLUMN payout_reduction_reason VARCHAR(500),
    ADD CONSTRAINT ck_application_payout_reduction CHECK (
        (payout_reduction_percent IS NULL AND payout_reduction_reason IS NULL) OR
        (payout_reduction_percent IS NOT NULL AND payout_reduction_percent BETWEEN 1 AND 99
            AND payout_reduction_reason IS NOT NULL AND btrim(payout_reduction_reason) <> '')
    );
