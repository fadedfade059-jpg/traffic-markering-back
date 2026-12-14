-- Порог вывода больше не задаётся в объявлении: заработок идёт в кошелёк без порога,
-- а минимальная сумма вывода — общая настройка кошелька (earnings.min-payout-usd)
ALTER TABLE campaign
    DROP CONSTRAINT chk_campaign_filled_outside_draft;

ALTER TABLE campaign
    ADD CONSTRAINT chk_campaign_filled_outside_draft CHECK (
        status = 'DRAFT'
        OR (title IS NOT NULL
            AND description IS NOT NULL
            AND rate_per_thousand_kopecks IS NOT NULL
            AND budget_kopecks IS NOT NULL));

ALTER TABLE campaign
    DROP COLUMN min_payout_kopecks;
