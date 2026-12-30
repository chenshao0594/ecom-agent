-- An unchanged count can hide a complete change of affected items.
alter table system_alert add members_digest char(64);
