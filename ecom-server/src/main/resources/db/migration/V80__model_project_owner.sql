create table model_project_owner (
    project_id varchar(128) primary key,
    tenant varchar(64) not null,
    foreign key (tenant) references workspace(id)
);

insert into model_project_owner(project_id,tenant)
select distinct project_id,tenant from research_policy where project_id is not null;
