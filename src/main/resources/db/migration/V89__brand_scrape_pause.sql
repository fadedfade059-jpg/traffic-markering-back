-- A 402 applies to the shared brand source across workers and restarts.
-- Resolve the observed incident by id only after verifying team and key limits.
create table brand_scrape_pause (
    id uuid primary key,
    paused_at timestamptz not null default clock_timestamp(),
    resolved_at timestamptz,
    resolution_ref uuid,
    check ((resolved_at is null) = (resolution_ref is null))
);
create unique index brand_scrape_one_pause on brand_scrape_pause ((true)) where resolved_at is null;
