-- Ожидание новой записи не меняет статус, дату подачи и условия расчёта.
ALTER TABLE application
    ADD COLUMN revision_requested_at timestamptz,
    ADD COLUMN revision_reason varchar(300),
    ADD COLUMN revision_count integer NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_application_revision_count CHECK (revision_count >= 0),
    ADD CONSTRAINT ck_application_revision_state CHECK (
        (revision_requested_at IS NULL AND revision_reason IS NULL) OR
        (revision_requested_at IS NOT NULL AND revision_reason IS NOT NULL
            AND length(btrim(revision_reason)) > 0 AND revision_count > 0 AND status = 'PENDING')
    );

-- По одной строке на запрос. У ранних заявок исходная запись могла отсутствовать.
-- Временные ссылки не храним. При отзыве отклика история удаляется вместе с ним.
CREATE TABLE application_revision (
    application_id uuid NOT NULL REFERENCES application(id) ON DELETE CASCADE,
    revision_count integer NOT NULL CHECK (revision_count > 0),
    requested_at timestamptz NOT NULL,
    reason varchar(300) NOT NULL CHECK (length(btrim(reason)) > 0),
    previous_recording_key varchar(512),
    submitted_at timestamptz,
    new_recording_key varchar(512) UNIQUE,
    PRIMARY KEY (application_id, revision_count),
    CHECK ((submitted_at IS NULL) = (new_recording_key IS NULL)),
    CHECK (new_recording_key IS NULL OR new_recording_key IS DISTINCT FROM previous_recording_key)
);

CREATE UNIQUE INDEX uq_application_open_revision ON application_revision (application_id)
    WHERE submitted_at IS NULL;
