create table campaign_report (
    tenant varchar(64) not null,connection_id varchar(64) not null,id varchar(64) not null,
    actor varchar(64) not null,advertiser varchar(120) not null,report_day date not null,revision int not null,
    checked_at timestamp(6) not null default current_timestamp(6),payload longtext not null,requests text not null,
    primary key(tenant,id),unique(tenant,connection_id,advertiser,report_day,revision),
    foreign key(tenant,connection_id) references platform_connection(tenant,id)
);
alter table platform_connection add ads_owner varchar(64);
alter table platform_connection add ads_advertiser varchar(120);
alter table platform_connection add ads_next timestamp(6);
alter table platform_connection add ads_error varchar(180);
alter table platform_connection add ads_generation varchar(64);
create index ads_next_due on platform_connection(ads_next);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(50,'读取广告活动日报',3,7,'','','ecom:sync:ads','W','diagnosis','T');
