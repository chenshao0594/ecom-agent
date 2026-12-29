create table industry_sample (
 tenant varchar(64) not null,id varchar(64) not null, actor varchar(64) not null,
 digest varchar(64) not null, checked_at timestamp(6) not null default current_timestamp(6),
 source_csv longtext not null,result longtext not null,
 primary key(tenant,id),foreign key(tenant) references workspace(id)
);
create index industry_history on industry_sample(tenant,checked_at);
