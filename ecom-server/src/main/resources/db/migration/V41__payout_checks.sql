create table payout_check (
    tenant varchar(64) not null,id varchar(64) not null,connection_id varchar(64) not null,
    statement_book varchar(64) not null,bank_book varchar(64) not null,actor varchar(64) not null,
    created_at timestamp(6) not null default current_timestamp(6),result longtext not null,
    primary key(tenant,id),unique(tenant,connection_id,statement_book,bank_book),
    foreign key(tenant,connection_id) references platform_connection(tenant,id),
    foreign key(tenant,statement_book) references material(tenant,id),
    foreign key(tenant,bank_book) references material(tenant,id)
);
insert into system_menu(parent_id,name,type,sort,path,component,permission,portal,capability,default_grant)
values(50,'核对平台打款及银行到账',3,6,'','','ecom:sync:payout','W','diagnosis','T');
