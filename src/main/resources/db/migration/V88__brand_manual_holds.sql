-- A user's claim is not a measured view count. Keep the original capture and
-- separate proof until an independently auditable resolution.
alter table brand_task
    drop constraint brand_task_eligibility_hold_check,
    drop constraint brand_hold_state,
    add column manual_hold_id uuid,
    add column manual_claimed_views bigint check(manual_claimed_views between 0 and 100000000000),
    add column manual_recording text references brand_recording(frozen_key),
    add constraint brand_hold_state check(eligibility_hold is null or (
        eligibility_hold in ('BLOCKED','BELOW_MIN','OWNERSHIP')
        and status='REVIEW' and not awaiting_match and selected_platform is not null
        and captured_at is not null and application_id is null
        and (views is not null or manual_hold_id is not null))),
    add constraint brand_claim_bound check(manual_recording is null or
        (manual_claimed_views is not null and manual_hold_id is not null and views is null and eligibility_hold is not null));
alter table brand_review_event add column manual_claimed_views bigint;
