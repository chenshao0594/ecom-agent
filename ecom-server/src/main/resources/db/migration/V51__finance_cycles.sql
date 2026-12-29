create table finance_cycle (
 tenant varchar(64) not null, connection_id varchar(64) not null, id varchar(64) not null,
 begins date not null, ends date not null, actor varchar(64) not null, revision int not null,
 payload longtext not null, requests text not null, checked_at timestamp(6) not null default current_timestamp(6),
 primary key(tenant,id), unique(tenant,connection_id,begins,ends,revision),
 foreign key (tenant,connection_id) references platform_connection(tenant,id)
);
create index latest_cycle on finance_cycle(tenant,connection_id,checked_at);
