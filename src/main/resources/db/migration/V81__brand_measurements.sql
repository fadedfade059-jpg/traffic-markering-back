-- Old quotes represent either recorded measurements or known failures.
alter table brand_quote add column measuring_until timestamptz;
alter table brand_task add column awaiting_match boolean not null default false;
-- Approval of a manual measurement requires an independent, dated decision
-- tied to the frozen object AND to the exact historical snapshot.
create table brand_proof_check (
    application_id uuid primary key references application(id),
    recording_key text not null references brand_recording(frozen_key),
    snapshot_id bigint not null references application_view_snapshot(id),
    actor_id bigint not null references users(id),
    observed_at timestamptz not null,
    observed_views bigint not null check(observed_views>=0),
    reviewed_at timestamptz not null default clock_timestamp()
);
