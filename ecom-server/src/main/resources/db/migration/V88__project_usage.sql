create table model_project_usage (
 tenant varchar(64) not null,id varchar(64) not null,month_key char(7) not null,engine varchar(16) not null,
 actor varchar(64) not null,checked_at timestamp(6) not null default current_timestamp(6),payload longtext not null,
 primary key(tenant,id),foreign key(tenant) references workspace(id)
);
create index provider_usage_history on model_project_usage(tenant,engine,month_key,checked_at);
