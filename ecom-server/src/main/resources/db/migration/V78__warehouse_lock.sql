create table warehouse_lock (
 tenant varchar(64) not null,id varchar(64) not null,product_id varchar(64) not null,
 pool varchar(64) not null,units bigint not null,source_mode varchar(8) not null,binding varchar(160) not null,
 requester varchar(64) not null,approver varchar(64),released_by varchar(64),state varchar(16) not null,
 active boolean,lock_ref varchar(160),release_ref varchar(160),created_at timestamp(6) not null default current_timestamp(6),
 primary key(tenant,id),unique(tenant,product_id,pool,active),
 foreign key(tenant,product_id) references listing_inventory(tenant,product_id)
);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(30,'仓库锁库审批与释放',3,7,'','','ecom:product:lock','W','diagnosis','T');
