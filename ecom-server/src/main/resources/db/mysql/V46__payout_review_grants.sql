update payout_check
set cycle_start=json_unquote(json_extract(result,'$.start')),
    cycle_end=json_unquote(json_extract(result,'$.end')),
    exception_count=json_extract(result,'$.exceptions')
where cycle_start is null;
alter table payout_check modify cycle_start date not null, modify cycle_end date not null, modify exception_count int not null;
alter table payout_review modify payout_id varchar(160) character set utf8mb4 collate utf8mb4_bin not null;
grant select, insert on ecom.payout_review to 'ecom_app'@'%';
