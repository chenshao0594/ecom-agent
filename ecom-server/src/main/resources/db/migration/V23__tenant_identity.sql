-- Keep workspace codes as stable business keys. Numeric tenant and user ids are the IAM boundary.
create table system_tenant (
    id bigint auto_increment primary key,
    workspace_id varchar(64) unique,
    login_name varchar(64) unique,
    website varchar(253) unique,
    foreign key (workspace_id) references workspace(id)
);
-- The platform realm is separate from all merchant workspaces, including ones named "platform".
insert into system_tenant (workspace_id, login_name) values (null, null);
insert into system_tenant (workspace_id, login_name) select id, lower(id) from workspace order by id;

create table system_users (
    id bigint auto_increment primary key,
    tenant_id bigint not null,
    username varchar(64) not null,
    password_hash varchar(100) not null,
    last_login_time timestamp(6),
    unique(tenant_id, username), unique(tenant_id, id),
    foreign key (tenant_id) references system_tenant(id)
);
insert into system_users (tenant_id,username,password_hash)
select t.id,m.login,a.password_hash from membership m join system_tenant t on t.workspace_id=m.tenant
join account a on a.login=m.login where not a.platform_admin;
insert into system_users (tenant_id,username,password_hash)
select t.id,a.login,a.password_hash from account a join system_tenant t on t.workspace_id is null where a.platform_admin;

create table system_oauth2_session (
    tenant_id bigint not null, user_id bigint not null, client_type integer not null,
    session_hash char(64) not null unique, access_hash char(64) not null unique, refresh_hash char(64) not null unique,
    expires_time timestamp(6) not null, refresh_expires_time timestamp(6) not null,
    primary key(tenant_id,user_id,client_type),
    foreign key(tenant_id,user_id) references system_users(tenant_id,id)
);
create index oauth_expiry on system_oauth2_session(refresh_expires_time);
create table system_login_log (
    id bigint auto_increment primary key, tenant_id bigint not null, user_id bigint, username varchar(64) not null,
    client_type integer not null, result varchar(32) not null, login_ip varchar(64),
    created_at timestamp(6) not null default current_timestamp(6)
);
create index tenant_login_log on system_login_log(tenant_id,id);
alter table browser_ticket add column session_hash char(64);
create index browser_session on browser_ticket(session_hash);
create index desktop_session on seller_desktop_ticket(session_hash);
update browser_ticket set expires_at=current_timestamp(6);
update seller_login set state='STOPPED',active=null,finished_at=current_timestamp(6),message='登录机制升级，请重新登录' where active;
