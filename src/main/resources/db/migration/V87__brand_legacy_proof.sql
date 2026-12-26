-- Preserve every original application, snapshot, monetary field and stats_recording_key.
-- Reissuing an upload or marking the evidence insufficient retires the previous generation.
alter table brand_task add column proof_revision integer not null default 0 check (proof_revision>=0);

create function brand_rotate_proof() returns trigger language plpgsql as $$
begin
    new.proof_revision := old.proof_revision + 1;
    return new;
end;
$$;
create trigger brand_rotate_proof before update of proof_issue on brand_task
    for each row when (new.proof_issue is not null) execute function brand_rotate_proof();

create table brand_proof_replacement (
    upload_key text primary key references brand_recording(upload_key),
    application_id uuid not null references application(id),
    snapshot_id bigint not null references application_view_snapshot(id),
    revision integer not null check (revision>0),
    views bigint not null check (views>=0),
    accepted_at timestamptz,
    size_bytes bigint,
    check ((accepted_at is null and size_bytes is null) or
           (accepted_at is not null and size_bytes is not null and size_bytes between 1 and 524288000)),
    unique(application_id,revision)
);

-- A legacy URL alone never authenticates an object. Only an exact original binding
-- or the frozen replacement of this generation can be shown and confirmed.
create view brand_current_proof as
select t.id as task_id,a.id as application_id,m.id as snapshot_id,
       case when t.proof_issue is null then r.frozen_key end as recording_key,
       (t.status='SUBMITTED' and a.status='PENDING' and (t.proof_issue is not null or
          (r.frozen_key is null and x.accepted_at is null))) as needs_replacement,
       t.proof_revision as revision
from brand_task t
join application a on a.id=t.application_id and a.brand_task_id=t.id and a.creator_id=t.creator_id
    and a.campaign_id=t.campaign_id and a.platform=t.selected_platform
join application_view_snapshot m on m.id=a.billing_snapshot_id and m.application_id=a.id and m.source='MANUAL'
    and m.captured_at=t.captured_at and a.submitted_at=m.captured_at and m.views=t.views
join brand_post p on p.task_id=t.id and p.platform=t.selected_platform and p.verified
    and p.video_key=a.video_key and p.url=a.video_url and p.published_at=a.video_published_at
left join brand_proof_replacement x on x.application_id=a.id and x.revision=t.proof_revision
left join brand_recording r on r.task_id=t.id and r.creator_id=t.creator_id and r.platform=p.platform
    and r.video_key=p.video_key and r.captured_at=m.captured_at and r.frozen_key is not null
    and ((t.proof_revision=0 and r.frozen_key=a.stats_recording_key
          and not exists(select from brand_proof_replacement used where used.upload_key=r.upload_key))
         or (x.accepted_at is not null and x.snapshot_id=m.id and x.views=m.views and x.upload_key=r.upload_key));
