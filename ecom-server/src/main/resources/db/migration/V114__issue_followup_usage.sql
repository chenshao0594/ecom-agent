-- Pre-existing entries have no reliable start time. Keep measurements null for them.
alter table issue_followup add column action_kind varchar(12);
alter table issue_followup add column started_at timestamp(6);
alter table issue_followup add column elapsed_ms bigint;
