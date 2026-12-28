create table shop_performance (
    tenant varchar(64) not null, shop_id varchar(64) not null, business_date date not null, currency char(3) not null,
    revision_at datetime(6) not null, imported_at timestamp(6) not null default current_timestamp(6),
    material_id varchar(64) not null, line integer not null, data longtext not null,
    primary key(tenant,shop_id,business_date,currency,revision_at),
    foreign key(tenant,shop_id) references shop(tenant,id),
    foreign key(tenant,material_id) references material(tenant,id)
);
