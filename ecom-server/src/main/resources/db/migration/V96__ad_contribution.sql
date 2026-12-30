-- Immutable reports. Only the latest version participates in cross-experiment exclusion.
create table ad_contribution (
    tenant varchar(64) not null,
    shop_id varchar(64) not null,
    experiment_id varchar(64) not null,
    revision int not null,
    actor varchar(64) not null,
    checked_at timestamp(6) not null default current_timestamp(6),
    payload longtext not null,
    primary key(tenant,shop_id,experiment_id,revision),
    foreign key(tenant,experiment_id) references ad_experiment(tenant,id),
    foreign key(tenant,shop_id) references shop(tenant,id)
);

-- Active order identifiers and advertiser / campaign / day tuples for the current report.
create table ad_contribution_claim (
    tenant varchar(64) not null,
    shop_id varchar(64) not null,
    kind varchar(12) not null,
    ref_key varchar(160) not null,
    experiment_id varchar(64) not null,
    revision int not null,
    primary key(tenant,shop_id,kind,ref_key),
    foreign key(tenant,shop_id,experiment_id,revision) references ad_contribution(tenant,shop_id,experiment_id,revision)
);
