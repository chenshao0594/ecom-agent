-- One row per completed API read, including successful rereads of an immutable snapshot.
create table shop_analytics_read (
    tenant varchar(64) not null, id varchar(64) not null, report_id varchar(64) not null,
    actor varchar(64) not null, started_at timestamp(6) not null, elapsed_ms bigint not null,
    reused boolean not null, entity_id varchar(40), insight_revision int,
    primary key(tenant,id), foreign key(tenant,report_id) references shop_analytics(tenant,id)
);
create index analytics_read_report on shop_analytics_read(tenant,report_id);
create index analytics_read_time on shop_analytics_read(tenant,started_at,id);
