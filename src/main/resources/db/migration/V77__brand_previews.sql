-- The preview has its own object key. Never send the source key to the chooser.
alter table brand_video add column preview_key text;
alter table brand_video add column preview_attempts integer not null default 0;
alter table brand_video add column preview_due timestamptz not null default now();
create index brand_preview_due on brand_video(preview_due,created_at)
    where enabled and preview_key is null and preview_attempts<3;
