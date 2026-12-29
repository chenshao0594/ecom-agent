create table model_trial (
 tenant varchar(64) not null, run_id varchar(64) not null, revision int not null,
 engine varchar(16) not null, month_key char(7) not null, actor varchar(64) not null,
 cost decimal(18,8) not null, meter_state varchar(16) not null,
 input_units int, output_units int, provider_ref varchar(160), result longtext,
 started_at timestamp(6) not null default current_timestamp(6),
 primary key(tenant,run_id), unique(tenant,engine,provider_ref),
 foreign key(tenant,revision) references research_policy(tenant,revision)
);
create index trial_month on model_trial(tenant,engine,month_key);
