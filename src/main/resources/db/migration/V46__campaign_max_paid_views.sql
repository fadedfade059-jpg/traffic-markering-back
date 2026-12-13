-- Потолок оплачиваемых просмотров одного ролика: просмотры сверх него не начисляются; NULL — без потолка
ALTER TABLE campaign
    ADD COLUMN max_paid_views BIGINT;

ALTER TABLE campaign
    ADD CONSTRAINT chk_campaign_max_paid_views CHECK (max_paid_views IS NULL OR max_paid_views > 0);
