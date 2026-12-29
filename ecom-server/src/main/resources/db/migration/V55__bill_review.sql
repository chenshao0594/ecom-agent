create table model_bill_review (
 tenant varchar(64) not null,bill_id varchar(64) not null,ref_key varchar(160) not null,revision int not null,
 actor varchar(64) not null,note varchar(500) not null,reviewed boolean not null,created_at timestamp(6) default current_timestamp(6),
 primary key(tenant,bill_id,ref_key,revision),foreign key(tenant,bill_id) references model_bill(tenant,id)
);
