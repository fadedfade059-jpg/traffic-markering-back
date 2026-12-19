-- Общая бронь для офферов TopGift и бота. Ссылок, авторов и платёжных данных здесь нет.
CREATE TABLE topgift_claim (
    source VARCHAR(8) NOT NULL CHECK (source IN ('OFFER', 'BOT')),
    request_id VARCHAR(80) NOT NULL,
    payload TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (source, request_id)
);

CREATE INDEX topgift_expiry ON topgift_claim (expires_at);

CREATE TABLE topgift_publication (
    platform VARCHAR(24) NOT NULL CHECK (platform IN ('TIKTOK', 'YOUTUBE_SHORTS', 'INSTAGRAM')),
    publication_id VARCHAR(64) NOT NULL,
    source VARCHAR(8) NOT NULL,
    request_id VARCHAR(80) NOT NULL,
    PRIMARY KEY (platform, publication_id),
    FOREIGN KEY (source, request_id) REFERENCES topgift_claim ON DELETE CASCADE
);

CREATE INDEX topgift_request ON topgift_publication (source, request_id);
