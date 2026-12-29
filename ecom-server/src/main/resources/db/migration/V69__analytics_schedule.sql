create table shop_analytics_schedule (
 tenant varchar(64) not null,connection_id varchar(64) not null,kind varchar(16) not null,
 actor varchar(64) not null,binding text not null,generation varchar(64) not null,
 state varchar(16) not null,target_day date not null,next_at timestamp(6) null,
 last_report varchar(64),message varchar(200) not null,
 primary key(tenant,connection_id,kind),
 foreign key(tenant,connection_id) references platform_connection(tenant,id)
);
create index shop_analytics_due on shop_analytics_schedule(next_at);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(50,'管理经营日报定时读取',3,13,'','','ecom:sync:reports','W','diagnosis','T');
