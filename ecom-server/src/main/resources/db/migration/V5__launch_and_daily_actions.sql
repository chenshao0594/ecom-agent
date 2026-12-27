alter table task add column capital_limit decimal(18,6);
alter table task add column budget_currency char(3);
alter table product add column draft_version integer not null default 0;
alter table order_revision add column refunded boolean;

create table daily_observation (
    seq bigint auto_increment primary key, tenant varchar(64) not null, shop_id varchar(64) not null,
    business_date date not null, sku varchar(160) not null, material_id varchar(64) not null, line integer not null,
    data longtext not null, unique(tenant,material_id,line),
    foreign key(tenant,shop_id) references shop(tenant,id), foreign key(tenant,material_id) references material(tenant,id)
);
create index observation_day on daily_observation(tenant,shop_id,business_date,sku,seq);
create table daily_brief (
    tenant varchar(64) not null, shop_id varchar(64) not null, business_date date not null, revision integer not null,
    id varchar(64) not null, source_count bigint not null, known_at timestamp(6) not null, payload longtext not null,
    primary key(tenant,shop_id,business_date,revision), unique(tenant,id), foreign key(tenant,shop_id) references shop(tenant,id)
);
create table daily_decision (
    tenant varchar(64) not null, brief_id varchar(64) not null, action_no integer not null, version integer not null,
    actor varchar(64) not null, decided_at timestamp(6) not null default current_timestamp(6), decision longtext not null,
    primary key(tenant,brief_id,action_no,version), foreign key(tenant,brief_id) references daily_brief(tenant,id)
);
