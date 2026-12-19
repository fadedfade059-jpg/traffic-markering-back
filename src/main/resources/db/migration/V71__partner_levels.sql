-- Роли на дату регистрации не зависят от позднейших изменений прав.
ALTER TABLE users ADD COLUMN referred_role varchar(32);
UPDATE users SET referred_role = 'CUSTOMER' WHERE referred_by IS NOT NULL;
ALTER TABLE users ADD CONSTRAINT ck_referral_role CHECK (referred_role IN ('CREATOR','CUSTOMER'));

ALTER TABLE partner ADD COLUMN owner_role varchar(32) NOT NULL DEFAULT 'CUSTOMER'
    CHECK (owner_role IN ('CREATOR','CUSTOMER'));
ALTER TABLE partner ADD COLUMN legacy_customer_rate boolean NOT NULL DEFAULT true;
ALTER TABLE partner ALTER COLUMN legacy_customer_rate SET DEFAULT false;

-- Старый сервер при переключении мог сохранить связь без роли. После
-- подтверждения регистрацию нельзя перезаписать повторной отправкой кода.
CREATE FUNCTION preserve_partner_attribution() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.verified_at IS NOT NULL THEN
        NEW.referred_by := OLD.referred_by;
        NEW.referred_role := OLD.referred_role;
    ELSIF NEW.referred_by IS NOT NULL AND NEW.referred_role IS NULL THEN
        NEW.referred_role := NEW.role;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER referral_attribution_guard
    BEFORE INSERT OR UPDATE OF referred_by, referred_role ON users
    FOR EACH ROW EXECUTE FUNCTION preserve_partner_attribution();

-- Старая программа платила 10%. Денежные проводки не пересчитываем.
ALTER TABLE referral_reward ADD COLUMN rate_bps integer NOT NULL DEFAULT 1000
    CHECK (rate_bps BETWEEN 1 AND 10000);
-- DEFAULT сохранён для подтверждений на прежней версии сервиса во время переключения.

-- Дата одобрения может предшествовать первому положительному начислению за просмотры.
-- Дальнейшая синхронизация просмотров не сдвигает дату. При отмене положительного
-- результата в расчёте останутся остальные подходящие видео этого креатора.
ALTER TABLE application ADD COLUMN referral_qualified_at timestamptz;
CREATE FUNCTION mark_referral_qualification() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status IN ('APPROVED','COMPLETED') AND NEW.accrued_kopecks > 0
       AND NEW.fraud_status IN ('CLEAN','VERIFIED') THEN
        NEW.referral_qualified_at := coalesce(NEW.referral_qualified_at, clock_timestamp());
    ELSE
        NEW.referral_qualified_at := NULL;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER application_referral_qualification
    BEFORE INSERT OR UPDATE OF status, accrued_kopecks, fraud_status ON application
    FOR EACH ROW EXECUTE FUNCTION mark_referral_qualification();
CREATE INDEX idx_application_referral_qualified ON application(creator_id, referral_qualified_at)
    WHERE referral_qualified_at IS NOT NULL;

-- Ранее по ссылке могли зарегистрироваться только заказчики. Тестовые заявки и
-- тестовые выплаты находятся в других таблицах и в эту выборку не попадают.
CREATE VIEW referral_qualifier AS
SELECT u.referred_by AS partner_id, u.id AS referral_id, u.referred_role AS role,
       a.referral_qualified_at AS activated_at, NULL::bigint AS top_up_id
FROM users u JOIN application a ON a.creator_id = u.id
WHERE u.referred_by IS NOT NULL AND u.verified_at IS NOT NULL AND u.referred_role = 'CREATOR'
  AND a.referral_qualified_at IS NOT NULL
UNION ALL
SELECT u.referred_by, u.id, u.referred_role, t.confirmed_at, w.id
FROM users u JOIN wallet b ON b.user_id = u.id
JOIN wallet_transaction w ON w.wallet_id = b.id JOIN transfer t ON t.transaction_id = w.id
WHERE u.referred_by IS NOT NULL AND u.verified_at IS NOT NULL AND u.referred_role = 'CUSTOMER'
  AND w.type = 'TOP_UP' AND w.status = 'CONFIRMED' AND w.amount_kopecks > 0
  AND t.confirmed_at IS NOT NULL;

CREATE VIEW referral_activation AS
SELECT partner_id, referral_id, role, min(activated_at) AS activated_at
FROM referral_qualifier GROUP BY partner_id, referral_id, role;
