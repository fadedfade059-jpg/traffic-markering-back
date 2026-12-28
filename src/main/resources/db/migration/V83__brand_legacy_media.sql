-- Historical keys are retained. Never authorize a mutable key for new delivery.
alter table brand_video add column legacy_copy text unique;
create view brand_delivery as
select v.*, case when v.upload_key is not null then v.file_key else v.legacy_copy end as delivery_key
from brand_video v;
