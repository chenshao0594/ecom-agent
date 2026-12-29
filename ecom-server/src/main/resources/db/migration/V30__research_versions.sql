-- Rate cards are append-only. Costs are in USD, rates per million units.
create table research_policy (
    tenant varchar(64) not null, revision int not null,
    engine varchar(16) not null, model_name varchar(100) not null,
    input_rate decimal(14,6) not null, output_rate decimal(14,6) not null,
    month_limit decimal(16,6) not null, call_limit decimal(16,6) not null,
    actor varchar(64) not null, restored_from int, created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,revision),foreign key(tenant) references workspace(id)
);
create table research_run (
    tenant varchar(64) not null, task_id varchar(64) not null, run_id varchar(64) not null,
    revision int not null, engine varchar(16) not null, month_key char(7) not null,
    cost decimal(18,8) not null, meter_state varchar(16) not null,
    input_units int, output_units int, outcome varchar(24) not null, elapsed_ms bigint, picked int,
    started_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,task_id,run_id),foreign key(tenant,task_id,run_id) references attempt(tenant,task_id,run_id)
);
create index research_budget on research_run(tenant,month_key,engine);
create index research_versions on research_run(tenant,revision);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(170,'调整模型预算与版本',3,1,'','','system:usage:configure','P','','S');
