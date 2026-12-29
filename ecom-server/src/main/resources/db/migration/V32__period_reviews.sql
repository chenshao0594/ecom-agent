create table period_review (
    tenant varchar(64) not null, shop_id varchar(64) not null, cadence varchar(8) not null,
    end_on date not null, revision int not null, actor varchar(64) not null,
    known_at timestamp(6) not null, payload longtext not null,
    primary key(tenant,shop_id,cadence,end_on,revision),
    foreign key(tenant,shop_id) references shop(tenant,id)
);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(40,'生成周月复盘',3,4,'','','ecom:diagnosis:period','W','diagnosis','O');
insert into system_role_menu(tenant_id,role_id,menu_id)
select r.tenant_id,r.id,m.id from system_role r cross join system_menu m
where r.code='operator' and m.permission='ecom:diagnosis:period';
