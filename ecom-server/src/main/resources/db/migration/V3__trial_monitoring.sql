alter table review add column checked_on date;
alter table review add column checked_at timestamp(6) null;
alter table review add column tracking longtext;
alter table review add column alerting boolean not null default false;
create index trial_order_updates on order_revision(tenant,shop_id,imported_at);
