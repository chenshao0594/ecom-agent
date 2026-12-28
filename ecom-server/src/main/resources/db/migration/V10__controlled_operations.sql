update tenant_package set capabilities=concat(capabilities,',execution,procurement')
where id='pilot' and capabilities in ('research,browser,diagnosis','browser,diagnosis,research');

create table merchant_action (
    seq bigint auto_increment primary key,
    tenant varchar(64) not null, id varchar(64) not null, shop_id varchar(64) not null,
    request_key varchar(64) not null, request_hash char(64) not null,
    kind varchar(16) not null, source_mode varchar(12) not null, account_id varchar(180) not null,
    object_id varchar(100) not null, sku_id varchar(80) not null, product_id varchar(64),
    reason varchar(600) not null, requester varchar(64) not null, approver varchar(64),
    expires_at timestamp(6) not null, created_at timestamp(6) not null default current_timestamp(6),
    changed_at timestamp(6) not null default current_timestamp(6),
    state varchar(20) not null, revision int not null, before_data longtext not null, proposed longtext not null,
    active_resource char(64), purchase_key char(64), submit_ref varchar(180), verify_at timestamp(6),
    unique(tenant,id), unique(tenant,shop_id,request_key), unique(active_resource), unique(purchase_key),
    foreign key(tenant,shop_id) references shop(tenant,id),
    foreign key(tenant,product_id) references product(tenant,id)
);
create index action_queue on merchant_action(state,verify_at);
create index action_shop on merchant_action(tenant,shop_id,seq);
create table merchant_action_event (
    tenant varchar(64) not null, action_id varchar(64) not null, revision int not null,
    state varchar(20) not null, actor varchar(64) not null, note varchar(600) not null,
    evidence longtext not null, created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,action_id,revision),
    foreign key(tenant,action_id) references merchant_action(tenant,id)
);
