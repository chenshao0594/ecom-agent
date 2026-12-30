-- Each alert refers to the exact duty policy active when it was opened.
create table alert_duty (
    tenant varchar(64) not null, category varchar(32) not null, revision int not null,
    enabled boolean not null, handler varchar(64), handler_id bigint, backup varchar(64), backup_id bigint,
    response_minutes int not null, actor varchar(64) not null, created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,category,revision), foreign key(tenant) references workspace(id)
);
alter table system_alert add column duty_revision int;
alter table system_alert add column duty_state varchar(24);
