alter table listing_inventory add column allocation longtext;
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(30,'分配共享库存',3,6,'','','ecom:product:allocate','W','diagnosis','T');
