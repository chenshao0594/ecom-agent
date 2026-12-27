create table platform_connection (
    tenant varchar(64) not null, id varchar(64) not null, shop_id varchar(64) not null,
    source_mode varchar(8) not null, remote_id varchar(80) not null, owner_login varchar(64) not null,
    enabled boolean not null, scheduled boolean not null, start_date date not null,
    watermark bigint, next_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,id), unique(tenant,shop_id,source_mode,remote_id),
    foreign key(tenant,shop_id) references shop(tenant,id)
);
create table platform_sync (
    seq bigint auto_increment primary key, tenant varchar(64) not null, id varchar(64) not null, connection_id varchar(64) not null,
    request_key varchar(64) not null, actor varchar(64) not null, state varchar(12) not null, phase varchar(16) not null,
    since_sec bigint not null, until_sec bigint not null, page_token text, pages int not null default 0,
    failures int not null default 0, lease_id varchar(64), lease_until timestamp(6), next_at timestamp(6) not null default current_timestamp(6),
    message varchar(500) not null default '', created_at timestamp(6) not null default current_timestamp(6), finished_at timestamp(6),
    unique(tenant,id), unique(tenant,connection_id,request_key), foreign key(tenant,connection_id) references platform_connection(tenant,id)
);
create index sync_due on platform_sync(state,next_at);
create table platform_page (
    tenant varchar(64) not null, run_id varchar(64) not null, phase varchar(16) not null, cursor_key char(64) not null,
    request_ids varchar(500) not null, observed_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,run_id,phase,cursor_key), foreign key(tenant,run_id) references platform_sync(tenant,id)
);
create table platform_order (
    tenant varchar(64) not null, run_id varchar(64) not null, order_id varchar(80) not null, updated_sec bigint not null,
    business_date date not null, state varchar(64) not null, currency varchar(3), total_amount decimal(22,6), items longtext not null,
    request_id varchar(128) not null, primary key(tenant,run_id,order_id), foreign key(tenant,run_id) references platform_sync(tenant,id)
);
create table platform_stock (
    tenant varchar(64) not null, run_id varchar(64) not null, sku_id varchar(80) not null, warehouse_id varchar(80) not null,
    product_id varchar(80) not null, seller_sku varchar(200) not null, available_qty bigint not null, committed_qty bigint,
    request_id varchar(128) not null, observed_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,run_id,sku_id,warehouse_id), foreign key(tenant,run_id) references platform_sync(tenant,id)
);
create table platform_recon (
    tenant varchar(64) not null, id varchar(64) not null, run_id varchar(64) not null, business_date date not null,
    order_book varchar(64), stock_book varchar(64), fingerprint char(64) not null, actor varchar(64) not null,
    created_at timestamp(6) not null default current_timestamp(6), summary longtext not null, primary key(tenant,id),
    unique(tenant,run_id,fingerprint), foreign key(tenant,run_id) references platform_sync(tenant,id),
    foreign key(tenant,order_book) references material(tenant,id), foreign key(tenant,stock_book) references material(tenant,id)
);
create table platform_difference (
    tenant varchar(64) not null, report_id varchar(64) not null, line_no integer not null, kind varchar(12) not null,
    identity_label varchar(200) not null, result varchar(20) not null, detail longtext not null,
    primary key(tenant,report_id,line_no), foreign key(tenant,report_id) references platform_recon(tenant,id)
);
create table platform_review (
    tenant varchar(64) not null, report_id varchar(64) not null, line_no integer not null, revision integer not null,
    actor varchar(64) not null, state varchar(20) not null, note varchar(600) not null, created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,report_id,line_no,revision), foreign key(tenant,report_id,line_no) references platform_difference(tenant,report_id,line_no)
);
