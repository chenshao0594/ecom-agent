create table finance_job (
 tenant varchar(64) not null,connection_id varchar(64) not null,id varchar(64) not null,
 shop_id varchar(64) not null,actor varchar(64) not null,kind varchar(16) not null,slot_key varchar(16),
 state varchar(16) not null,created_at timestamp(6) not null default current_timestamp(6),
 next_at timestamp(6),lease_id varchar(64),last_cycle varchar(64),finished int not null default 0,
 begins date,ends date,cursor_day date,message varchar(180),
 primary key(tenant,id),unique(tenant,connection_id,slot_key),foreign key(tenant,connection_id) references platform_connection(tenant,id)
);
create index finance_job_due on finance_job(next_at);
