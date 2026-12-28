create table shop_strategy (
    tenant varchar(64) not null, shop_id varchar(64) not null, revision integer not null,
    strategy longtext not null, actor varchar(64) not null, created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant, shop_id, revision),
    foreign key(tenant, shop_id) references shop(tenant,id)
);
alter table task add column strategy_snapshot longtext;

create table product_stage (
    tenant varchar(64) not null, product_id varchar(64) not null, revision integer not null,
    stage varchar(24) not null, goal varchar(500) not null, constraints_note varchar(500) not null,
    budget decimal(18,6) not null, currency char(3) not null, review_on date not null,
    actor varchar(64) not null, created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant, product_id, revision),
    foreign key(tenant, product_id) references product(tenant,id)
);
