-- Additive migration. Preserve every historical link, deadline and settlement.
alter table brand_task
    add column inspection_attempts integer not null default 0,
    add column inspect_after timestamptz,
    add column instructions text;
alter table brand_post
    add column verified boolean not null default true,
    add column registered_at timestamptz;
create index brand_post_pending on brand_post(task_id) where not verified;
create table brand_review_event (
    id bigint generated always as identity primary key,
    task_id uuid not null references brand_task,
    platform varchar(32),
    video_key text,
    actor_id bigint references users,
    outcome text not null,
    reason text not null check(length(trim(reason)) > 0),
    recorded_at timestamptz not null default clock_timestamp()
);
create index brand_review_history on brand_review_event(task_id, recorded_at);

alter table brand_character add column request_id uuid, add unique(campaign_id,request_id);
alter table brand_video add column upload_key text unique,
    add column preview_retried boolean not null default false;
create table brand_quote (
    task_id uuid not null,
    platform varchar(32) not null,
    id uuid not null unique,
    captured_at timestamptz not null,
    expires_at timestamptz not null,
    views bigint, amount bigint, likes bigint, comments bigint, shares bigint, saves bigint,
    primary key(task_id, platform),
    foreign key(task_id,platform) references brand_post(task_id,platform) on delete cascade
);
create table brand_recording (
    upload_key text primary key,
    creator_id bigint not null references users,
    task_id uuid not null, platform varchar(32) not null, video_key text not null,
    captured_at timestamptz not null,
    expires_at timestamptz not null,
    mime text not null,
    frozen_key text unique,
    foreign key(task_id,platform) references brand_post(task_id,platform)
);
