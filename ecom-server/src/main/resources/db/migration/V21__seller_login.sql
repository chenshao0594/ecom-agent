create table seller_login (
    seq bigint auto_increment primary key, tenant varchar(64) not null, id varchar(64) not null, shop_id varchar(64) not null,
    request_key varchar(64) not null, actor varchar(64) not null, session_hash char(64) not null,
    source_mode varchar(8) not null, remote_id varchar(80) not null, market varchar(16) not null, config_hash char(64) not null,
    state varchar(16) not null, active boolean, run_id varchar(64), nonce_hash char(64), connection_id varchar(64),
    message varchar(180) not null, created_at timestamp(6) not null default current_timestamp(6),
    deadline timestamp(6) not null, heartbeat timestamp(6) not null, finished_at timestamp(6),
    unique(tenant,id), unique(tenant,shop_id,request_key), unique(tenant,shop_id,active),
    foreign key(tenant,shop_id) references shop(tenant,id)
);
create index seller_queue on seller_login(active,state,seq);
create index seller_session on seller_login(session_hash,active);

create table seller_desktop_ticket (
    tenant varchar(64) not null, login_id varchar(64) not null, session_hash char(64) not null, actor varchar(64) not null,
    ticket_hash char(64) not null, permission varchar(12) not null, expires_at timestamp(6) not null, consumed boolean not null,
    primary key(tenant,login_id,session_hash), foreign key(tenant,login_id) references seller_login(tenant,id)
);

create table seller_grant (
    tenant varchar(64) not null, shop_id varchar(64) not null, remote_id varchar(80) not null, config_hash char(64) not null,
    encrypted_token text, expires_at timestamp(6) not null,
    primary key(tenant,shop_id), foreign key(tenant,shop_id) references shop(tenant,id)
);
