-- Historical assignments and uploaded material retain their original scope.
-- New uploads record which platforms the advertiser actually authorized.
alter table brand_video add column allowed_platforms text[];
alter table brand_video add constraint brand_video_platforms_valid
    check (allowed_platforms is null or
      (cardinality(allowed_platforms) between 1 and 3 and
       allowed_platforms <@ array['TIKTOK','YOUTUBE_SHORTS','INSTAGRAM']::text[]));
