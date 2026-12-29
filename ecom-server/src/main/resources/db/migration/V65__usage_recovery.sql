create table model_usage_recovery (
 tenant varchar(64) not null,run_id varchar(64) not null,bill_id varchar(64) not null,
 engine varchar(16) not null,provider_ref varchar(160) not null,local_ref varchar(160) not null,
 actor varchar(64) not null,note varchar(500) not null,previous_cost decimal(18,8) not null,
 actual_cost decimal(18,8) not null,created_at timestamp(6) not null default current_timestamp(6),
 primary key(tenant,run_id),unique(tenant,engine,provider_ref),
 foreign key(tenant,bill_id) references model_bill(tenant,id)
);
