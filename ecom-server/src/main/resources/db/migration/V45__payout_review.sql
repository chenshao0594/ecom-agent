alter table payout_check add cycle_start date;
alter table payout_check add cycle_end date;
alter table payout_check add exception_count int;
create index payout_period on payout_check(tenant,connection_id,cycle_end,cycle_start,created_at);
create table payout_review (
    tenant varchar(64) not null,check_id varchar(64) not null,payout_id varchar(160) not null,
    revision int not null,actor varchar(64) not null,state varchar(16) not null,note varchar(500) not null,
    created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,check_id,payout_id,revision),
    foreign key(tenant,check_id) references payout_check(tenant,id),
    check (state in ('OPEN','REVIEWED'))
);
