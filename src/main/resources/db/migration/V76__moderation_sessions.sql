-- Одна текущая сессия на менеджера. Новый идентификатор делает кнопки от прошлой сессии неактуальными.
-- Пустая сессия сохраняется до явной команды, чтобы очередь сама не перешла в обычный режим.
CREATE TABLE moderation_session (
    moderator_id BIGINT PRIMARY KEY REFERENCES moderator (id) ON DELETE CASCADE,
    id BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    total BIGINT NOT NULL DEFAULT 0 CHECK (total >= 0),
    finished_at TIMESTAMPTZ
);

-- Снимок хранит только ключ и версию работы. Намеренно без FK к application:
-- создание снимка не должно брать блокировки строк откликов и мешать обычному SKIP LOCKED.
-- Удалённые отклики исключает JOIN. Элементы удаляются при исчерпании или закрытии прохода.
CREATE TABLE moderation_session_item (
    moderator_id BIGINT NOT NULL REFERENCES moderation_session (moderator_id) ON DELETE CASCADE,
    application_id UUID NOT NULL,
    revision_count INTEGER NOT NULL CHECK (revision_count >= 0),
    skipped BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (moderator_id, application_id)
);
