create table candidate_grade (
    tenant varchar(64) not null,task_id varchar(64) not null,quote_line int not null,revision int not null,
    approved boolean not null,reason varchar(500) not null,actor varchar(64) not null,
    created_at timestamp(6) not null default current_timestamp(6),
    primary key(tenant,task_id,quote_line,revision),
    foreign key(tenant,task_id) references task(tenant,id)
);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(20,'评价选品结果',3,4,'','','ecom:task:grade','W','research','O');
insert into system_role_menu(tenant_id,role_id,menu_id)
select r.tenant_id,r.id,m.id from system_role r cross join system_menu m
where r.code='operator' and m.permission='ecom:task:grade';
