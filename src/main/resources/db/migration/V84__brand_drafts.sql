-- Telegram references only. The upload worker reads brand_bot_batch exclusively.
create table brand_bot_draft (
    id uuid primary key,
    user_id bigint not null references users on delete cascade,
    chat_id bigint not null check (chat_id > 0),
    campaign_id uuid not null references campaign on delete cascade,
    character_id uuid not null references brand_character on delete cascade,
    batch_id integer not null check (batch_id between 100000 and 999999),
    files jsonb not null check (jsonb_array_length(files) between 1 and 50),
    expires_at timestamptz not null default (now() + interval '30 minutes')
);
create index brand_bot_draft_history on brand_bot_draft(user_id,chat_id,expires_at desc);
create index brand_bot_draft_expiry on brand_bot_draft(expires_at);
