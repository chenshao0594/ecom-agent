create table listing_inventory (
    tenant varchar(64) not null, product_id varchar(64) not null,
    group_code varchar(64), connection_id varchar(64), sku_id varchar(80), pools longtext not null,
    revision int not null, actor varchar(64) not null, updated_at timestamp(6) not null,
    primary key(tenant,product_id), unique(tenant,connection_id,sku_id),
    foreign key(tenant,product_id) references product(tenant,id),
    foreign key(tenant,connection_id) references platform_connection(tenant,id)
);
create index listing_siblings on listing_inventory(tenant,group_code);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(30,'关联同款与共享库存',3,5,'','','ecom:product:sites','W','diagnosis','T');
