alter table platform_settlement add column previous_id varchar(64);
alter table platform_settlement add foreign key (tenant,previous_id) references platform_settlement(tenant,id);
alter table settlement_line add column change_kind varchar(24);
create table settlement_watch (
    tenant varchar(64) not null, connection_id varchar(64) not null, business_date date not null,
    last_batch varchar(64) not null, enabled boolean not null,
    expires_at timestamp(6) not null, next_at timestamp(6) not null, message varchar(500) not null default '',
    primary key(tenant,connection_id,business_date),unique(tenant,last_batch),
    foreign key(tenant,connection_id) references platform_connection(tenant,id),
    foreign key(tenant,last_batch) references platform_settlement(tenant,id)
);
create index watch_due on settlement_watch(enabled,next_at);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(50,'跟踪卖家结算调整',3,5,'','','ecom:sync:track','W','diagnosis','T');
