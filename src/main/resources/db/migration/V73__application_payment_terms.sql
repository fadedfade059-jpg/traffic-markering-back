-- Для старых работ не выдаём сегодняшние условия за исторические.
-- Ранее начисленные и уже зачисленные деньги эта миграция не меняет.
ALTER TABLE application
    ADD COLUMN terms_source varchar(16) CHECK (terms_source IN ('LEGACY','SUBMISSION','REVIEWED')),
    ADD COLUMN terms_min_views bigint,
    ADD COLUMN terms_max_views bigint,
    ADD COLUMN terms_max_reward_kopecks bigint,
    ADD COLUMN legacy_reserved_views bigint,
    ADD COLUMN legacy_reserved_kopecks bigint,
    ADD COLUMN quote_terms_key varchar(384),
    ADD COLUMN restored_total_kopecks bigint CHECK (restored_total_kopecks > 0),
    ADD COLUMN restored_by bigint,
    ADD COLUMN restored_at timestamptz,
    ADD COLUMN restoration_evidence varchar(500),
    ADD CONSTRAINT ck_work_restore CHECK (
        (restored_total_kopecks IS NULL AND terms_source IS DISTINCT FROM 'REVIEWED')
        OR (terms_source IS NOT DISTINCT FROM 'REVIEWED' AND restored_total_kopecks IS NOT NULL
            AND restored_by IS NOT NULL AND restored_at IS NOT NULL AND restoration_evidence IS NOT NULL));

UPDATE application a
SET terms_source = 'LEGACY', terms_min_views = c.min_paid_views,
    terms_max_views = c.max_paid_views, terms_max_reward_kopecks = c.max_reward_per_video_kopecks,
    legacy_reserved_views = CASE WHEN a.accrued_kopecks > 0 THEN coalesce(a.billing_views, a.views) END,
    legacy_reserved_kopecks = a.accrued_kopecks,
    base_rate_kopecks = coalesce(a.base_rate_kopecks, c.rate_per_thousand_kopecks)
FROM campaign c
WHERE c.id = a.campaign_id AND a.status <> 'IN_PROGRESS';

-- Во время смены версий прежний сервер ещё может отправить заявку.
CREATE FUNCTION capture_missing_work_terms() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status <> 'IN_PROGRESS' AND NEW.terms_source IS NULL THEN
        SELECT min_paid_views, max_paid_views, max_reward_per_video_kopecks,
               coalesce(NEW.base_rate_kopecks, rate_per_thousand_kopecks)
        INTO NEW.terms_min_views, NEW.terms_max_views, NEW.terms_max_reward_kopecks, NEW.base_rate_kopecks
        FROM campaign WHERE id = NEW.campaign_id FOR SHARE;
        NEW.terms_source := 'SUBMISSION';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER application_capture_missing_terms BEFORE INSERT OR UPDATE OF status ON application
    FOR EACH ROW EXECUTE FUNCTION capture_missing_work_terms();

-- Не перезаписываем прежние суммы при последующих проверках.
CREATE TABLE application_accrual_history (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    application_id uuid NOT NULL,
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    previous_kopecks bigint,
    accrued_kopecks bigint NOT NULL,
    credited_kopecks bigint NOT NULL,
    status varchar(32) NOT NULL,
    fraud_status varchar(32),
    terms_source varchar(16),
    min_views bigint,
    max_views bigint,
    views bigint,
    rate_kopecks bigint,
    restored_by bigint
);
CREATE INDEX idx_accrual_history_work ON application_accrual_history(application_id, id);
CREATE FUNCTION log_application_accrual() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO application_accrual_history(application_id, previous_kopecks, accrued_kopecks,
        credited_kopecks, status, fraud_status, terms_source, min_views, max_views, views, rate_kopecks, restored_by)
    VALUES (NEW.id, OLD.accrued_kopecks, NEW.accrued_kopecks, NEW.credited_kopecks,
        NEW.status, NEW.fraud_status, NEW.terms_source, NEW.terms_min_views, NEW.terms_max_views,
        coalesce(NEW.billing_views, NEW.views), NEW.base_rate_kopecks, NEW.restored_by);
    RETURN NULL;
END $$;
CREATE TRIGGER application_accrual_history_change AFTER UPDATE ON application
    FOR EACH ROW WHEN (OLD.accrued_kopecks IS DISTINCT FROM NEW.accrued_kopecks
                   OR OLD.credited_kopecks IS DISTINCT FROM NEW.credited_kopecks)
    EXECUTE FUNCTION log_application_accrual();
