-- Старые назначения ссылаются на первую версию записи экрана.
ALTER TABLE moderation_assignment
    ADD COLUMN revision_count integer NOT NULL DEFAULT 0,
    ADD COLUMN awaiting_revision boolean NOT NULL DEFAULT false;
