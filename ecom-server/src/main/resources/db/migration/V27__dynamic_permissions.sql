-- MES role types 1=system, 2=custom. CommonStatus 0=enabled, 1=disabled.
create table system_dept (
    id bigint auto_increment primary key, tenant_id bigint not null, parent_id bigint not null default 0,
    name varchar(64) not null, sort int not null, status int not null default 0, data_scope_type int not null default 5,
    unique (tenant_id,id), unique (tenant_id,parent_id,name),
    foreign key(tenant_id) references system_tenant(id)
);
alter table system_users add column nickname varchar(64);
alter table system_users add column dept_id bigint;
alter table system_users add column mobile varchar(32);
alter table system_users add column email varchar(128);
alter table system_users add column remark varchar(500);
alter table system_users add column status int not null default 0;
alter table system_users add column deleted boolean not null default false;
alter table system_users add foreign key(tenant_id,dept_id) references system_dept(tenant_id,id);
alter table material add column created_by varchar(64);

create table system_role (
    id bigint auto_increment primary key, tenant_id bigint not null, name varchar(64) not null,
    code varchar(64) not null, type int not null, sort int not null, status int not null default 0, remark varchar(500),
    unique(tenant_id,id), unique(tenant_id,code), unique(tenant_id,name),
    foreign key(tenant_id) references system_tenant(id)
);
create table system_user_role (
    tenant_id bigint not null, user_id bigint not null, role_id bigint not null,
    primary key(tenant_id,user_id,role_id),
    foreign key(tenant_id,user_id) references system_users(tenant_id,id),
    foreign key(tenant_id,role_id) references system_role(tenant_id,id) on delete cascade
);
-- Shared application catalog. W=merchant, P=platform, A=both. default_grant seeds existing personas only.
create table system_menu (
    id bigint auto_increment primary key, parent_id bigint not null, name varchar(64) not null,
    type int not null, sort int not null, path varchar(160) not null, component varchar(120) not null,
    permission varchar(100) not null, portal char(1) not null, capability varchar(24) not null,
    default_grant char(1), status int not null default 0, visible boolean not null default true,
    icon varchar(64), keep_alive boolean not null default true, unique(parent_id,name)
);
create table system_role_menu (
    tenant_id bigint not null, role_id bigint not null, menu_id bigint not null,
    primary key(tenant_id,role_id,menu_id),
    foreign key(tenant_id,role_id) references system_role(tenant_id,id) on delete cascade,
    foreign key(menu_id) references system_menu(id) on delete cascade
);
create table system_role_doc_permission (
    tenant_id bigint not null, role_id bigint not null, resource_code varchar(64) not null, data_scope int not null,
    primary key(tenant_id,role_id,resource_code),
    foreign key(tenant_id,role_id) references system_role(tenant_id,id) on delete cascade
);

insert into system_menu(id,parent_id,name,type,sort,path,component,permission,portal,capability,default_grant) values
    (1,0,'运营中心',1,1,'','','','W','','R'),
    (2,0,'系统管理',1,2,'','','','A','','R'),
    (3,0,'平台运营',1,3,'','','','P','','S'),
    (10,1,'运营工作台',2,10,'home','home','ecom:home:query','W','','R'),
    (20,1,'任务中心',2,20,'tasks','tasks','ecom:task:query','W','research','R'),
    (21,20,'创建任务',3,1,'','','ecom:task:create','W','research','O'),
    (22,20,'暂停、恢复与接管',3,2,'','','ecom:task:update','W','research','O'),
    (23,20,'导入调研样例',3,3,'','','ecom:task:sample','W','research','O'),
    (30,1,'商品中心',2,30,'products','products','ecom:product:query','W','research','R'),
    (31,30,'编辑上架草案',3,1,'','','ecom:product:update','W','research','O'),
    (32,30,'调整定价',3,2,'','','ecom:product:price','W','research','O'),
    (33,30,'变更商品阶段',3,3,'','','ecom:product:stage','W','research','O'),
    (34,30,'建立试卖复查',3,4,'','','ecom:product:review','W','research','O'),
    (40,1,'经营分析',2,40,'diagnosis','diagnosis','ecom:diagnosis:query','W','diagnosis','R'),
    (41,40,'生成每日清单',3,1,'','','ecom:diagnosis:generate','W','diagnosis','O'),
    (42,40,'处理行动项',3,2,'','','ecom:diagnosis:update','W','diagnosis','O'),
    (43,40,'创建广告实验',3,3,'','','ecom:diagnosis:experiment','W','diagnosis','O'),
    (50,1,'平台同步与对账',2,50,'sync','sync','ecom:sync:query','W','diagnosis','R'),
    (51,50,'配置店铺连接',3,1,'','','ecom:sync:connect','W','diagnosis','T'),
    (52,50,'登录与接管卖家桌面',3,2,'','','ecom:sync:login','W','diagnosis','T'),
    (53,50,'发起同步',3,3,'','','ecom:sync:run','W','diagnosis','O'),
    (54,50,'对账与复查',3,4,'','','ecom:sync:review','W','diagnosis','O'),
    (60,1,'操作审批',2,60,'actions','actions','ecom:action:query','W','execution','R'),
    (61,60,'提交与撤回申请',3,1,'','','ecom:action:create','W','execution','O'),
    (62,60,'审批与驳回',3,2,'','','ecom:action:approve','W','execution','T'),
    (63,60,'执行与核验',3,3,'','','ecom:action:execute','W','execution','O'),
    (64,60,'回执与复盘',3,4,'','','ecom:action:review','W','execution','O'),
    (65,60,'导出单据',3,5,'','','ecom:action:export','W','execution','R'),
    (70,1,'企业资料',2,70,'materials','materials','ecom:material:query','W','','R'),
    (71,70,'上传资料',3,1,'','','ecom:material:create','W','','O'),
    (72,70,'下载原件',3,2,'','','ecom:material:download','W','','R'),
    (80,1,'企业设置',2,80,'settings','settings','system:shop:query','W','','R'),
    (81,80,'新增与停用店铺',3,1,'','','system:shop:manage','W','','T'),
    (82,80,'店铺选品策略',3,2,'','','system:shop:strategy','W','','T'),
    (83,80,'分配店铺',3,3,'','','system:shop:assign','W','','T'),
    (100,2,'用户管理',2,100,'users','users','system:user:query','A','','T'),
    (101,100,'新增用户',3,1,'','','system:user:create','A','','T'),
    (102,100,'修改与启停',3,2,'','','system:user:update','A','','T'),
    (103,100,'删除用户',3,3,'','','system:user:delete','A','','T'),
    (104,100,'重置密码',3,4,'','','system:user:update-password','A','','T'),
    (105,100,'导出用户',3,5,'','','system:user:export','A','','T'),
    (106,100,'导入用户',3,6,'','','system:user:import','A','','T'),
    (107,100,'分配角色',3,7,'','','system:permission:assign-user-role','A','','T'),
    (110,2,'角色管理',2,110,'roles','roles','system:role:query','A','','T'),
    (111,110,'新增角色',3,1,'','','system:role:create','A','','T'),
    (112,110,'修改与启停',3,2,'','','system:role:update','A','','T'),
    (113,110,'删除角色',3,3,'','','system:role:delete','A','','T'),
    (114,110,'分配菜单权限',3,4,'','','system:permission:assign-role-menu','A','','T'),
    (115,110,'导出角色',3,5,'','','system:role:export','A','','T'),
    (120,2,'部门管理',2,120,'depts','depts','system:dept:query','A','','T'),
    (121,120,'新增部门',3,1,'','','system:dept:create','A','','T'),
    (122,120,'修改部门',3,2,'','','system:dept:update','A','','T'),
    (123,120,'删除部门',3,3,'','','system:dept:delete','A','','T'),
    (130,2,'菜单管理',2,130,'menus','menus','system:menu:query','P','','S'),
    (131,130,'新增菜单',3,1,'','','system:menu:create','P','','S'),
    (132,130,'修改菜单',3,2,'','','system:menu:update','P','','S'),
    (133,130,'删除菜单',3,3,'','','system:menu:delete','P','','S'),
    (140,2,'账号安全',2,140,'logins','logins','system:profile:query','A','','R'),
    (141,140,'查看登录日志',3,1,'','','system:login-log:query','A','','T'),
    (150,3,'企业管理',2,150,'tenants','tenants','system:tenant:query','P','','S'),
    (151,150,'开通企业',3,1,'','','system:tenant:create','P','','S'),
    (152,150,'修改企业',3,2,'','','system:tenant:update','P','','S'),
    (160,3,'套餐管理',2,160,'plans','plans','system:tenant-package:query','P','','S'),
    (161,160,'管理套餐',3,1,'','','system:tenant-package:manage','P','','S'),
    (170,3,'资源用量',2,170,'usage','usage','system:usage:query','P','','S'),
    (180,3,'授权审计',2,180,'audit','audit','system:audit:query','P','','S');

insert into system_dept(tenant_id,name,sort) select id,'总经办',0 from system_tenant;
insert into system_role(tenant_id,name,code,type,sort) select id,'超级管理员','super_admin',1,0 from system_tenant where workspace_id is null;
insert into system_role(tenant_id,name,code,type,sort) select id,'系统管理员','tenant_admin',1,0 from system_tenant where workspace_id is not null;
insert into system_role(tenant_id,name,code,type,sort) select id,'运营成员','operator',1,10 from system_tenant where workspace_id is not null;
insert into system_role(tenant_id,name,code,type,sort) select id,'只读成员','viewer',1,20 from system_tenant where workspace_id is not null;
insert into system_user_role(tenant_id,user_id,role_id)
select u.tenant_id,u.id,r.id from system_users u join system_tenant t on t.id=u.tenant_id
left join membership m on m.tenant=t.workspace_id and m.login=u.username
join system_role r on r.tenant_id=u.tenant_id and r.code=case when t.workspace_id is null then 'super_admin'
    when m.role='ADMIN' then 'tenant_admin' when m.role='OPERATOR' then 'operator' else 'viewer' end;
insert into system_role_menu(tenant_id,role_id,menu_id)
select r.tenant_id,r.id,m.id from system_role r cross join system_menu m where m.portal<>'P' and
    ((r.code='viewer' and m.default_grant='R') or (r.code='operator' and m.default_grant in ('R','O')));
-- Legacy operators and viewers retain their existing shop-level visibility.
insert into system_role_doc_permission(tenant_id,role_id,resource_code,data_scope)
select tenant_id,id,'task',1 from system_role where code in ('viewer','operator');
insert into system_role_doc_permission(tenant_id,role_id,resource_code,data_scope)
select tenant_id,id,'product',1 from system_role where code in ('viewer','operator');
insert into system_role_doc_permission(tenant_id,role_id,resource_code,data_scope)
select tenant_id,id,'material',1 from system_role where code in ('viewer','operator');
insert into system_role_doc_permission(tenant_id,role_id,resource_code,data_scope)
select tenant_id,id,'action',1 from system_role where code in ('viewer','operator');
insert into system_role_doc_permission(tenant_id,role_id,resource_code,data_scope)
select tenant_id,id,'experiment',1 from system_role where code in ('viewer','operator');
