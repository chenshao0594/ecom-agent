create table draft_image (
 tenant varchar(64) not null,action_id varchar(64) not null,content longtext not null,
 remote_uri varchar(500),upload_ref varchar(160),
 primary key(tenant,action_id), foreign key(tenant,action_id) references merchant_action(tenant,id)
);
