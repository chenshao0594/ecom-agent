-- Latest entity observations have no date window and cannot be merged into historical day exports.
create table shop_insight (
    tenant varchar(64) not null, connection_id varchar(64) not null, kind varchar(16) not null,
    entity_id varchar(40) not null, revision int not null, report_id varchar(64) not null,
    actor varchar(64) not null, request_id varchar(128) not null, payload longtext not null,
    checked_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,connection_id,kind,entity_id,revision),
    foreign key(tenant,connection_id) references platform_connection(tenant,id),
    foreign key(tenant,report_id) references shop_analytics(tenant,id)
);
