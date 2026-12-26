-- Одна выдача порождает ровно один оплачиваемый отклик независимо от числа площадок.
ALTER TABLE application
    ADD COLUMN brand_task_id uuid REFERENCES brand_task(id),
    ADD COLUMN brand_bonus_kopecks bigint,
    ADD CONSTRAINT ck_brand_bonus CHECK (brand_bonus_kopecks IS NULL
        OR (brand_task_id IS NOT NULL AND brand_bonus_kopecks > 0));
CREATE UNIQUE INDEX uq_application_brand_task ON application(brand_task_id)
    WHERE brand_task_id IS NOT NULL;
CREATE UNIQUE INDEX uq_application_brand_bonus ON application(campaign_id, creator_id)
    WHERE brand_bonus_kopecks IS NOT NULL;

-- Условия серии замораживаются с первой выдачи, в том числе если бонус тогда был отключён.
CREATE TABLE brand_series (
    campaign_id uuid NOT NULL REFERENCES campaign(id) ON DELETE CASCADE,
    creator_id bigint NOT NULL REFERENCES users(id),
    goal integer NOT NULL CHECK (goal >= 0),
    bonus bigint NOT NULL CHECK (bonus >= 0 AND (bonus = 0 OR goal > 0)),
    awarded_id uuid UNIQUE REFERENCES application(id),
    PRIMARY KEY (campaign_id, creator_id)
);
CREATE INDEX idx_brand_task_accounting ON brand_task(campaign_id, creator_id, status);

-- Обычная подача и подтверждение бренд-публикации могут прийти одновременно.
-- Блокировка одного ключа защищает и неоплаченные ссылки на остальных площадках.
CREATE FUNCTION check_brand_post_assignment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.video_key IS NULL THEN RETURN NEW; END IF;
    IF TG_TABLE_NAME = 'application' THEN
        IF NEW.brand_task_id IS NOT NULL OR NEW.status = 'REJECTED' THEN RETURN NEW; END IF;
        IF TG_OP = 'UPDATE' AND NEW.video_key IS NOT DISTINCT FROM OLD.video_key
               AND OLD.status <> 'REJECTED' THEN RETURN NEW; END IF;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended(NEW.video_key, 0));
    IF TG_TABLE_NAME = 'application' THEN
        IF EXISTS (SELECT 1 FROM brand_post WHERE video_key = NEW.video_key) THEN
            RAISE EXCEPTION 'Публикация привязана к бренд-аккаунту' USING ERRCODE = '23505';
        END IF;
    ELSIF EXISTS (
        SELECT 1 FROM application WHERE video_key = NEW.video_key AND status <> 'REJECTED'
            AND brand_task_id IS DISTINCT FROM NEW.task_id
    ) THEN
        RAISE EXCEPTION 'Публикация уже подана на оплату' USING ERRCODE = '23505';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER brand_post_check_application BEFORE INSERT OR UPDATE OF video_key ON brand_post
    FOR EACH ROW EXECUTE FUNCTION check_brand_post_assignment();
CREATE TRIGGER application_check_brand_post BEFORE INSERT OR UPDATE OF video_key, status ON application
    FOR EACH ROW EXECUTE FUNCTION check_brand_post_assignment();
