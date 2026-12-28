-- Дата проверки фиксируется при начислении, последующие изменения ролика её не сдвигают.
CREATE TABLE earning_source (
    credit_id BIGINT PRIMARY KEY REFERENCES wallet_transaction(id) ON DELETE CASCADE,
    application_id UUID REFERENCES application(id) ON DELETE SET NULL,
    approved_at TIMESTAMPTZ
);

-- Точный состав резерва сохраняется и при нескольких одновременных частичных выводах.
-- Отмена освобождает его по статусу проводки. История связей остаётся для сверки.
CREATE TABLE payout_funding (
    payout_id BIGINT NOT NULL REFERENCES wallet_transaction(id) ON DELETE CASCADE,
    credit_id BIGINT NOT NULL REFERENCES wallet_transaction(id) ON DELETE CASCADE,
    amount_kopecks BIGINT NOT NULL CHECK (amount_kopecks > 0),
    PRIMARY KEY (payout_id, credit_id)
);
CREATE INDEX idx_payout_funding_credit ON payout_funding(credit_id);
ALTER TABLE transfer ADD COLUMN payout_approved_at TIMESTAMPTZ;

-- Раньше в EARNING хранилось только объявление. Восстанавливаем источник, лишь если за всю
-- историю по паре «креатор, объявление» был один оплаченный ролик и все суммы сходятся.
WITH credits AS (
    SELECT w.user_id, t.campaign_id, SUM(t.amount_kopecks) AS total, MIN(t.created_at) AS first_credit
    FROM wallet_transaction t JOIN wallet w ON w.id = t.wallet_id
    WHERE t.type = 'EARNING' AND t.status = 'DONE'
    GROUP BY w.user_id, t.campaign_id
), paid AS (
    SELECT a.*, count(*) OVER (PARTITION BY creator_id, campaign_id) AS n
    FROM application a WHERE credited_kopecks > 0
)
INSERT INTO earning_source(credit_id, application_id, approved_at)
SELECT t.id, a.id, a.moderated_at
FROM paid a
JOIN credits c ON c.user_id = a.creator_id AND c.campaign_id = a.campaign_id
JOIN wallet w ON w.user_id = c.user_id
JOIN wallet_transaction t ON t.wallet_id = w.id AND t.campaign_id = c.campaign_id
WHERE a.n = 1 AND a.credited_kopecks = c.total AND a.status IN ('APPROVED', 'COMPLETED')
  AND a.moderated_at <= c.first_credit AND t.type = 'EARNING' AND t.status = 'DONE';

-- Реконструкция FIFO для кошельков, где известна вся история приходов и выводов.
-- Не подставляем чужие даты в кошельках со смешанными расходами или неполной историей.
WITH complete AS (
    SELECT w.id
    FROM wallet w JOIN wallet_transaction t ON t.wallet_id = w.id
    WHERE t.status NOT IN ('CANCELLED', 'REJECTED')
    GROUP BY w.id, w.balance_kopecks
    HAVING bool_and(t.type IN ('EARNING','ADMIN_CREDIT','REFERRAL_REWARD','PAYOUT'))
       AND bool_or(t.type = 'PAYOUT') AND sum(t.amount_kopecks) = w.balance_kopecks
), slices AS (
    SELECT t.id, t.wallet_id, t.amount_kopecks, t.type,
           sum(abs(t.amount_kopecks)) OVER (PARTITION BY wallet_id, amount_kopecks > 0 ORDER BY t.id) AS stop
    FROM wallet_transaction t JOIN complete w ON t.wallet_id = w.id
    WHERE t.status NOT IN ('CANCELLED', 'REJECTED')
)
INSERT INTO payout_funding(payout_id, credit_id, amount_kopecks)
SELECT p.id, c.id, least(p.stop, c.stop) - greatest(p.stop + p.amount_kopecks, c.stop - c.amount_kopecks)
FROM slices p JOIN slices c ON c.wallet_id = p.wallet_id AND c.id < p.id
WHERE p.type = 'PAYOUT' AND c.amount_kopecks > 0
  AND c.stop > p.stop + p.amount_kopecks AND p.stop > c.stop - c.amount_kopecks;

UPDATE transfer t SET payout_approved_at = first_approval
FROM (
    SELECT f.payout_id, min(s.approved_at) AS first_approval
    FROM payout_funding f JOIN earning_source s ON s.credit_id = f.credit_id
    GROUP BY f.payout_id
) funding
WHERE t.transaction_id = funding.payout_id AND first_approval IS NOT NULL;
