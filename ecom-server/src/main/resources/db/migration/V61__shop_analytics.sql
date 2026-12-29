create table shop_analytics (
 tenant varchar(64) not null,connection_id varchar(64) not null,id varchar(64) not null,kind varchar(16) not null,
 begins date not null,ends date not null,actor varchar(64) not null,revision int not null,
 payload longtext not null,requests text not null,checked_at timestamp(6) not null default current_timestamp(6),
 primary key(tenant,id),unique(tenant,connection_id,kind,begins,ends,revision),
 foreign key(tenant,connection_id) references platform_connection(tenant,id)
);
create index analytics_history on shop_analytics(tenant,connection_id,kind,checked_at);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(50,'读取商品表现',3,8,'','','ecom:sync:performance','W','diagnosis','T'),
      (50,'读取视频与达人表现',3,9,'','','ecom:sync:creators','W','diagnosis','T');
