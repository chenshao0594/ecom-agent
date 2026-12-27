create table tenant_package (
    id varchar(64) primary key, name varchar(80) not null unique, active boolean not null default true,
    capabilities varchar(160) not null
);
insert into tenant_package values ('pilot','运营试点',true,'research,browser,diagnosis'),('analysis','经营分析',true,'diagnosis');
create table workspace (
    id varchar(64) primary key, name varchar(80) not null unique, active boolean not null default true,
    package_id varchar(64) not null default 'pilot', expires_at datetime(6),
    member_limit integer not null default 10 check (member_limit>0), quota integer not null default 100 check (quota>=0),
    concurrency integer not null default 3 check (concurrency>0), foreign key(package_id) references tenant_package(id)
);
create view workspace_access as select w.*,p.name as package_name,p.capabilities,
    (w.active and p.active and (w.expires_at is null or w.expires_at>current_timestamp(6))) as available
    from workspace w join tenant_package p on p.id=w.package_id;
create table account (login varchar(64) primary key, password_hash varchar(100) not null, platform_admin boolean not null default false);
create table membership (
    tenant varchar(64) not null, login varchar(64) not null, role varchar(16) not null check (role in ('ADMIN','OPERATOR','VIEWER')),
    active boolean not null default true, primary key (tenant,login),
    foreign key (tenant) references workspace(id), foreign key (login) references account(login)
);
create table shop (
    tenant varchar(64) not null, id varchar(64) not null, name varchar(120) not null, market varchar(16) not null,
    source_key varchar(120) not null, enabled boolean not null default true, time_zone varchar(64) not null default 'America/Los_Angeles',
    daily_owner varchar(64), primary key (tenant,id), foreign key(tenant) references workspace(id)
);
create table member_shop (
    tenant varchar(64) not null, login varchar(64) not null, shop_id varchar(64) not null,
    primary key(tenant,login,shop_id), foreign key(tenant,login) references membership(tenant,login),
    foreign key(tenant,shop_id) references shop(tenant,id)
);
create table material (
    tenant varchar(64) not null, id varchar(64) not null, shop_id varchar(64) not null, kind varchar(16) not null,
    filename varchar(180) not null, digest char(64) not null, raw_file longblob not null, row_data longtext not null, row_count integer not null,
    created_at timestamp(6) not null default current_timestamp(6), primary key (tenant,id), unique (tenant,shop_id,kind,digest),
    foreign key (tenant,shop_id) references shop(tenant,id)
);
create table order_revision (
    tenant varchar(64) not null, shop_id varchar(64) not null, order_id varchar(160) not null, line_id varchar(160) not null,
    revision_at datetime(6) not null, imported_at timestamp(6) not null default current_timestamp(6),
    material_id varchar(64) not null, line integer not null, data longtext not null, business_date date not null, sku varchar(160) not null,
    currency char(3) not null, quantity integer, net_sales decimal(18,6) not null, product_cost decimal(18,6) not null,
    logistics decimal(18,6) not null, fees decimal(18,6) not null, ads decimal(18,6) not null, after_sale decimal(18,6) not null,
    primary key (tenant,shop_id,order_id,line_id,revision_at), foreign key(tenant,material_id) references material(tenant,id),
    foreign key(tenant,shop_id) references shop(tenant,id)
);
create table task (
    tenant varchar(64) not null, id varchar(64) not null, owner_login varchar(64) not null, request_id char(36) not null,
    goal varchar(1200) not null, shop_id varchar(64) not null, market varchar(16) not null, wanted integer not null check (wanted between 1 and 3),
    quote_id varchar(64), evidence_id varchar(64), use_page boolean not null, manual_review boolean not null,
    status varchar(24) not null, message varchar(1200) not null, reserved integer not null check (reserved in (0,1)),
    billed integer not null default 0 check (billed in (0,1)), attempts integer not null default 0, run_id varchar(64),
    expires_at timestamp(6) null, next_at timestamp(6) not null default current_timestamp(6), controller varchar(64),
    page_evidence longtext, report longtext, created_at timestamp(6) not null default current_timestamp(6),
    updated_at timestamp(6) not null default current_timestamp(6), primary key(tenant,id), unique(tenant,owner_login,request_id),
    foreign key(tenant,shop_id) references shop(tenant,id), foreign key(tenant,quote_id) references material(tenant,id),
    foreign key(tenant,evidence_id) references material(tenant,id), foreign key(tenant,owner_login) references membership(tenant,login)
);
create index task_schedule on task(tenant,status,next_at);
create table task_event (
    seq bigint auto_increment primary key, tenant varchar(64) not null, task_id varchar(64) not null, code varchar(32) not null,
    message varchar(1200) not null, created_at timestamp(6) not null default current_timestamp(6), foreign key(tenant,task_id) references task(tenant,id)
);
create index event_cursor on task_event(tenant,task_id,seq);
create table attempt (
    tenant varchar(64) not null, task_id varchar(64) not null, run_id varchar(64) not null,
    primary key(tenant,task_id,run_id), foreign key(tenant,task_id) references task(tenant,id)
);
create table usage_event (
    tenant varchar(64) not null, task_id varchar(64) not null, run_id varchar(64) not null, kind varchar(32) not null,
    amount integer not null check(amount>=0), primary key(tenant,task_id,run_id,kind),
    foreign key(tenant,task_id,run_id) references attempt(tenant,task_id,run_id)
);
create table product (
    tenant varchar(64) not null, id varchar(64) not null, shop_id varchar(64) not null, sku varchar(160) not null, spec varchar(350) not null,
    task_id varchar(64) not null, candidate longtext not null, draft longtext, pricing longtext,
    primary key(tenant,id), unique(tenant,shop_id,sku,spec), foreign key(tenant,task_id) references task(tenant,id),
    foreign key(tenant,shop_id) references shop(tenant,id)
);
create table access_log (
    id bigint auto_increment primary key, tenant varchar(160) not null, actor varchar(160) not null,
    resource varchar(500) not null, reason varchar(1200) not null, created_at timestamp(6) not null default current_timestamp(6)
);
create view platform_audit as select id,tenant,actor,resource,reason,created_at from access_log;
create table browser_ticket (
    tenant varchar(64) not null, ticket varchar(64) not null, task_id varchar(64) not null, run_id varchar(64) not null,
    actor varchar(64) not null, mode varchar(16) not null, used boolean not null default false, expires_at timestamp(6) not null,
    primary key(tenant,ticket), foreign key(tenant,task_id,run_id) references attempt(tenant,task_id,run_id)
);
create table review (
    tenant varchar(64) not null, id varchar(64) not null, product_id varchar(64) not null, due_on date not null,
    criteria varchar(600) not null, owner_login varchar(64) not null, prediction longtext not null, result longtext,
    completed_at timestamp(6) null, start_on date, ad_budget decimal(18,6), target_profit decimal(18,6), currency char(3),
    primary key(tenant,id), foreign key(tenant,product_id) references product(tenant,id)
);
create index due_reviews on review(tenant,due_on);
create table daily_report (
    tenant varchar(64) not null, shop_id varchar(64) not null, business_date date not null, owner_login varchar(64) not null,
    known_at timestamp(6) not null, metrics longtext not null, primary key(tenant,shop_id,business_date),
    foreign key(tenant,shop_id) references shop(tenant,id)
);
