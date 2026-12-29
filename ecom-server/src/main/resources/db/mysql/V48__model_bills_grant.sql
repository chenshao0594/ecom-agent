alter table research_run modify provider_ref varchar(160) character set utf8mb4 collate utf8mb4_bin;
grant select,insert on ecom.model_bill to 'ecom_app'@'%';
