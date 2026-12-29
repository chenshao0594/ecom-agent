create table model_capacity (
    revision int primary key, global_limit int not null, tenant_limit int not null,
    actor varchar(64) not null, created_at timestamp(6) not null default current_timestamp(6)
);
insert into model_capacity(revision,global_limit,tenant_limit,actor) values(1,8,2,'system');

-- Short-lived dispatch permits only. Accounting and recovery use research_run and model_trial.
create table model_slot (
    tenant varchar(64) not null, kind varchar(16) not null, run_id varchar(64) not null,
    acquired_at timestamp(6) not null default current_timestamp(6), expires_at timestamp(6) not null,
    primary key(tenant,kind,run_id),foreign key(tenant) references workspace(id)
);
alter table task add model_wait_since timestamp(6) null;
create index task_capacity_queue on task(status,model_wait_since);
