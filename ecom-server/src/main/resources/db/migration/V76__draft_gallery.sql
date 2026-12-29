create table draft_gallery (
 tenant varchar(64) not null,action_id varchar(64) not null,slot int not null,
 content longtext not null,image_type varchar(8) not null,remote_uri varchar(500),upload_ref varchar(160),
 primary key(tenant,action_id,slot),foreign key(tenant,action_id) references merchant_action(tenant,id)
);
