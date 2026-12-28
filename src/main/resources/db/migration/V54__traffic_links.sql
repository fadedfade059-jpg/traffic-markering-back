-- Имя для админки. Публичный код ведёт только на главную сайта.
CREATE TABLE traffic_link (
    code VARCHAR(16) PRIMARY KEY CHECK (code ~ '^[A-Za-z0-9_-]{16}$'),
    name VARCHAR(100) NOT NULL CHECK (btrim(name) <> ''),
    -- Нормализация Unicode в приложении, в том числе для баз с локалью C.
    name_key TEXT NOT NULL UNIQUE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Один случайный UUID на открытие. Нет идентификатора посетителя, IP, заголовков и адреса страницы.
CREATE TABLE traffic_visit (
    event_id UUID PRIMARY KEY,
    code VARCHAR(16) NOT NULL REFERENCES traffic_link (code),
    visited_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_traffic_visit_time ON traffic_visit (visited_at);
CREATE INDEX idx_traffic_visit_link_time ON traffic_visit (code, visited_at);
