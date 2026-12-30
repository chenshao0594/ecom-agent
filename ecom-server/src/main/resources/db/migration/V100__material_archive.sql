-- An original stays in MySQL until the copy is read back and verified.
alter table material modify column raw_file longblob null;
alter table material add archive_pending boolean not null default false;
alter table material add archive_store varchar(72) null;
alter table material add archive_version int not null default 0;
alter table material add verified_at timestamp(6) null;
alter table material add constraint material_original check (
    (raw_file is not null and archive_store is null) or (raw_file is null and archive_store is not null)
);
