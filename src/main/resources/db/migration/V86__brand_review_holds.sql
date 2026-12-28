-- All existing captures, terms and ledger entries stay in place.
alter table brand_task
    add column eligibility_hold text check(eligibility_hold in ('BLOCKED','BELOW_MIN')),
    add column proof_issue text,
    add constraint brand_hold_state check (eligibility_hold is null or
        (status='REVIEW' and not awaiting_match and selected_platform is not null
         and captured_at is not null and views is not null and application_id is null));
alter table brand_recording add column proof_version uuid not null default gen_random_uuid() unique;
alter table brand_review_event
    add column proof_version uuid references brand_recording(proof_version),
    add column archived_source_verified boolean;
