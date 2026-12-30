-- Source is immutable. A repeated observation of the same order line uses the existing history.
create table issue_followup (
    tenant varchar(64) not null, connection_id varchar(64) not null, id varchar(64) not null,
    revision int not null, product varchar(40) not null, metric varchar(8) not null,
    order_id varchar(80) not null, sku varchar(40) not null, issue_value varchar(300),
    source_kind varchar(16) not null, source_revision int not null, report_id varchar(64) not null,
    actor varchar(64) not null, note varchar(300) not null, resolved boolean not null,
    due_on date, due_at timestamp(6), created_at timestamp(6) default current_timestamp(6) not null,
    primary key(tenant,id,revision),
    unique(tenant,connection_id,product,metric,order_id,sku,revision),
    foreign key(tenant,connection_id,source_kind,product,source_revision)
        references shop_insight(tenant,connection_id,kind,entity_id,revision),
    foreign key(tenant,report_id) references shop_analytics(tenant,id)
);
create index issue_followup_due on issue_followup(resolved,due_at);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(50,'处理商品问题复查',3,14,'','','ecom:sync:followup','W','diagnosis','T'),
      (50,'查询售后单',3,15,'','','ecom:sync:returns','W','diagnosis','T');
