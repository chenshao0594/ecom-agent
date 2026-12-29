create table feedback_alias (
 tenant varchar(64) not null, shop_id varchar(64) not null, revision int not null,
 actor varchar(64) not null, created_at timestamp(6) not null default current_timestamp(6),
 terms text not null, primary key(tenant,shop_id,revision),
 foreign key (tenant,shop_id) references shop(tenant,id)
);
