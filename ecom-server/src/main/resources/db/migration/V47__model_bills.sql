alter table research_run add provider_ref varchar(160);
create unique index model_receipt on research_run(tenant,engine,provider_ref);
create table model_bill (
 tenant varchar(64) not null,id varchar(64) not null,engine varchar(16) not null,month_key char(7) not null,
 actor varchar(64) not null,checked_at timestamp(6) not null default current_timestamp(6),result longtext not null,
 primary key(tenant,id),foreign key(tenant) references workspace(id)
);
create index bill_period on model_bill(tenant,engine,month_key,checked_at);
