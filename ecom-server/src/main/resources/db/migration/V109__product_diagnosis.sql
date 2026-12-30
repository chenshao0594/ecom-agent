-- Existing grants on both append-only tables apply to the additional fields.
alter table shop_insight add column page_requests text;
alter table shop_analytics_read add column metric varchar(8);
