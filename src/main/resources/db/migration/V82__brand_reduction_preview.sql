-- Historical drafts have no matching amount. They require a new confirmation.
alter table moderation_assignment
    add column reduction_work_id uuid,
    add column reduction_video_amount bigint,
    add column reduction_series_amount bigint,
    add constraint ck_brand_reduction_preview check (
        (reduction_work_id is null and reduction_video_amount is null and reduction_series_amount is null)
        or (reduction_work_id is not null and reduction_video_amount is not null and reduction_video_amount >= 0
            and reduction_series_amount is not null and reduction_series_amount >= 0)
    );
