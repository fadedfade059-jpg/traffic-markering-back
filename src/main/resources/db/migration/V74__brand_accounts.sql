alter table campaign add column brand_accounts boolean not null default false;
create table brand_config (
 campaign_id uuid primary key references campaign on delete cascade,
 cap bigint not null check (cap>0), bonus bigint not null, goal integer not null,
 delay integer not null check (delay between 0 and 167)
);
create table brand_character (
 id uuid primary key, campaign_id uuid not null references campaign on delete cascade,
 name varchar(100) not null, bio text not null, instructions text not null, examples text not null,
 avatars text not null, rate bigint check(rate>0), enabled boolean not null,
 created_at timestamptz not null default now(), unique(campaign_id,name)
);
create table brand_video (
 id uuid primary key, campaign_id uuid not null references campaign on delete cascade,
 character_id uuid not null references brand_character on delete cascade,
 title varchar(255) not null, file_key text not null unique, fingerprint text not null,
 enabled boolean not null default true, created_at timestamptz not null default now(),
 unique(campaign_id,fingerprint)
);
create index brand_video_catalog on brand_video(character_id,enabled,created_at desc);
create table brand_profile (
 id uuid primary key, creator_id bigint not null references users,
 character_id uuid not null references brand_character on delete cascade,
 account_id uuid not null, platform varchar(32) not null, external_id text not null,
 username text not null, archived boolean not null default false
);
create unique index brand_profile_platform on brand_profile(creator_id,character_id,platform) where not archived;
create unique index brand_profile_identity on brand_profile(platform,external_id);
create table brand_task (
 id uuid primary key, campaign_id uuid not null references campaign, creator_id bigint not null references users,
 video_id uuid not null references brand_video, status varchar(32) not null,
 rate bigint not null, cap bigint not null, bonus bigint not null, goal integer not null, delay integer not null,
 min_views bigint, max_views bigint, min_seconds integer,
 created_at timestamptz not null, expires_at timestamptz not null,
 application_id uuid unique references application, selected_platform varchar(32), views bigint, captured_at timestamptz,
 check(status in ('RESERVED','PUBLISHED','SUBMITTED','APPROVED','REJECTED','EXPIRED','CLOSED','REVIEW','INSPECTION'))
);
create index brand_task_budget on brand_task(campaign_id,status);
create index brand_task_pending on brand_task(creator_id,status,expires_at);
create unique index brand_task_original on brand_task(creator_id,video_id) where status <> 'EXPIRED';
create table brand_slot (
 task_id uuid not null references brand_task, video_id uuid not null references brand_video,
 platform varchar(32) not null, profile_id uuid not null references brand_profile,
 slot smallint not null check(slot between 1 and 3), primary key(task_id,platform),
 unique(video_id,platform,slot)
);
create table brand_post (
 task_id uuid not null, platform varchar(32) not null, url text not null, video_key text not null unique,
 published_at timestamptz not null, views bigint, primary key(task_id,platform),
 foreign key(task_id,platform) references brand_slot(task_id,platform)
);
create table brand_penalty (
 creator_id bigint primary key references users, misses integer not null default 0,
 blocked_until timestamptz
);
