ALTER TABLE application
    ADD COLUMN payout_reduction_prior_credits_kopecks BIGINT,
    ADD CONSTRAINT ck_application_reduction_prior_credits CHECK (
        payout_reduction_prior_credits_kopecks IS NULL OR
        (payout_reduction_percent IS NOT NULL AND payout_reduction_prior_credits_kopecks >= 0)
    );

-- Старые согласованные снижения считались без вычета прошлых выплат по более поздним роликам.
-- Сохраняем их базу расчёта. Деньги из кошельков по-прежнему нельзя распределить повторно.
UPDATE application
SET payout_reduction_prior_credits_kopecks = 0
WHERE payout_reduction_percent IS NOT NULL;
