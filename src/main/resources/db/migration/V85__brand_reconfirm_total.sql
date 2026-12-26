-- Only the amount may be re-confirmed. The creator had already confirmed
-- this exact link and snapshot in the submission window, before source review.
alter table brand_quote add column reconfirm_amount boolean not null default false;
