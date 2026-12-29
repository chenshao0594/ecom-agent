-- No fabricated start/end times on old attempts. Existing analysis runs keep their original measurements.
alter table attempt add column step varchar(16);
alter table attempt add column started_at timestamp(6) null;
alter table attempt add column outcome varchar(24);
alter table attempt add column elapsed_ms bigint;
alter table model_trial add column elapsed_ms bigint;
create index attempt_history on attempt(tenant,started_at,run_id);
create index trial_history on model_trial(tenant,started_at,run_id);
