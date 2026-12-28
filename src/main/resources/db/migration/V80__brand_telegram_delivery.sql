-- Additive. Existing reminded_at remains the terminal or uncertain delivery marker.
alter table brand_task add column reminder_attempts smallint not null default 0;
alter table brand_task add column reminder_next_at timestamptz;

-- Only explicitly confirmed uploads. Metadata for retries expires after 24 hours.
-- Signed URLs and Telegram credentials never enter this table.
create table brand_bot_batch (
    id uuid primary key,
    user_id bigint not null references users on delete cascade,
    chat_id bigint not null check (chat_id > 0),
    campaign_id uuid not null references campaign on delete cascade,
    character_id uuid not null references brand_character on delete cascade,
    destination text not null,
    files jsonb not null,
    created_at timestamptz not null default now(),
    lease_id uuid,
    lease_until timestamptz,
    finished_at timestamptz,
    revision integer not null default 0 check (revision>=0)
);
create index brand_bot_batch_owner on brand_bot_batch(user_id,chat_id,created_at desc);
create index brand_bot_batch_pending on brand_bot_batch(created_at) where finished_at is null;
