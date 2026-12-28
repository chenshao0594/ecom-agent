create table ad_experiment (
    seq bigint auto_increment primary key, tenant varchar(64) not null, shop_id varchar(64) not null,
    id varchar(64) not null, product_id varchar(64) not null, campaign_id varchar(40) not null,
    request_key char(36) not null, source_task varchar(64) not null, stage_revision integer not null,
    actor varchar(64) not null, created_at timestamp(6) not null default current_timestamp(6),
    inputs longtext not null, result longtext not null,
    unique(tenant,id), unique(tenant,shop_id,request_key),
    foreign key(tenant,product_id) references product(tenant,id),
    foreign key(tenant,shop_id) references shop(tenant,id)
);
create index experiment_history on ad_experiment(tenant,shop_id,product_id,campaign_id,seq);
