-- До первой подтверждённой смены используется прежняя настройка платформы.
-- Уже созданные переводы всегда сохраняют собственный transfer.tron_address.
CREATE TABLE top_up_address (
    singleton BOOLEAN PRIMARY KEY DEFAULT true CHECK (singleton),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    address VARCHAR(34),
    updated_at TIMESTAMPTZ,
    CHECK ((version = 0 AND address IS NULL AND updated_at IS NULL)
        OR (version > 0 AND address IS NOT NULL AND updated_at IS NOT NULL))
);
INSERT INTO top_up_address DEFAULT VALUES;

CREATE TABLE top_up_address_history (
    version BIGINT PRIMARY KEY CHECK (version > 0),
    previous_address VARCHAR(34),
    address VARCHAR(34) NOT NULL,
    actor_id BIGINT NOT NULL REFERENCES users(id),
    changed_at TIMESTAMPTZ NOT NULL,
    CHECK (address IS DISTINCT FROM previous_address)
);

-- Один запрос на сотрудника. Коды входа и подтверждения реквизитов не взаимозаменяемы.
CREATE TABLE top_up_address_challenge (
    actor_id BIGINT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    challenge_id UUID NOT NULL UNIQUE,
    expected_version BIGINT NOT NULL CHECK (expected_version >= 0),
    previous_address VARCHAR(34),
    address VARCHAR(34) NOT NULL,
    code_hash VARCHAR(60),
    attempts SMALLINT NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 5),
    requested_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
