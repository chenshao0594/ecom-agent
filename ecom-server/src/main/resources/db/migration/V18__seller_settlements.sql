create table platform_settlement (
    seq bigint auto_increment primary key, tenant varchar(64) not null, id varchar(64) not null,
    run_id varchar(64) not null, request_key char(36) not null, actor varchar(64) not null,
    business_date date not null, book_id varchar(64), state varchar(12) not null, total int not null,
    processed int not null default 0, failures int not null default 0, lease_id varchar(64), lease_until timestamp(6),
    next_at timestamp(6) not null default current_timestamp(6), message varchar(500) not null default '',
    created_at timestamp(6) not null default current_timestamp(6), finished_at timestamp(6),
    unique(tenant,id), unique(tenant,run_id,request_key),
    foreign key(tenant,run_id) references platform_sync(tenant,id),
    foreign key(tenant,book_id) references material(tenant,id)
);
create index settlement_due on platform_settlement(state,next_at,lease_until);
create table settlement_line (
    tenant varchar(64) not null, batch_id varchar(64) not null, order_id varchar(80) not null,
    order_state varchar(64), payment decimal(22,6), payment_currency varchar(3),
    book_line int, book_amount decimal(22,6), book_currency varchar(3), costs text,
    request_id varchar(128), checked_at timestamp(6), currency varchar(3),
    revenue decimal(22,6), fee_tax decimal(22,6), shipping decimal(22,6), net decimal(22,6),
    statements text, difference decimal(23,6), contribution decimal(24,6), result varchar(20) not null,
    primary key(tenant,batch_id,order_id), foreign key(tenant,batch_id) references platform_settlement(tenant,id)
);
create index settlement_work on settlement_line(tenant,batch_id,result,order_id);
create table settlement_review (
    tenant varchar(64) not null, batch_id varchar(64) not null, order_id varchar(80) not null,
    revision int not null, actor varchar(64) not null, state varchar(12) not null, note varchar(600) not null,
    created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,batch_id,order_id,revision),
    foreign key(tenant,batch_id,order_id) references settlement_line(tenant,batch_id,order_id)
);
