alter table brand_task add column reminded_at timestamptz;
create index brand_task_reminders on brand_task (created_at, creator_id)
    where status='RESERVED' and reminded_at is null;
