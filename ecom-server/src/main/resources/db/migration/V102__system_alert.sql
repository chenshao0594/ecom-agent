-- Serialize changes to the platform-wide snapshot, independent of workspace locks.
create table alert_scan (id int primary key, scanned_at timestamp(6) null);
insert into alert_scan(id) values(1);
create table system_alert (
    id char(36) primary key, tenant varchar(64) not null, category varchar(32) not null,
    revision int not null, amount bigint not null, is_current boolean,
    created_at timestamp(6) not null default current_timestamp(6),
    ack_at timestamp(6) null, actor varchar(64), note varchar(240),
    destination char(64), delivery varchar(16) not null, attempts int not null default 0,
    due_at timestamp(6) null, lease_id char(36), status_code int, sent_at timestamp(6) null,
    unique(tenant,category,revision), unique(tenant,category,is_current),
    foreign key(tenant) references workspace(id)
);
create index alert_due on system_alert(is_current,due_at);
create index alert_time on system_alert(created_at,id);
create index alert_material on material(archive_pending,created_at);
create index alert_experiment on model_trial(meter_state,tenant);
create index alert_run on research_run(meter_state,tenant);
create index alert_merchant on merchant_action(state,tenant);
create index alert_schedule on shop_analytics_schedule(state,tenant);
