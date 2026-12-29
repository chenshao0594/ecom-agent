-- Products without warehouses generate no platform_stock rows, but still count for pagination.
create table platform_sync_product (
    tenant varchar(64) not null,
    run_id varchar(64) not null,
    product_id varchar(80) not null,
    primary key (tenant,run_id,product_id),
    foreign key (tenant,run_id) references platform_sync(tenant,id)
);
