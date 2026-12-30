-- Delivery retries (due_at) and human response deadlines have independent lifecycles.
alter table system_alert add column assignee varchar(64);
alter table system_alert add column assigned_by varchar(64);
alter table system_alert add column respond_by timestamp(6) null;
alter table system_alert add column assignment_version int not null default 0;
-- Immutable on an event. A subsequent reassignment has a higher assignment_version.
alter table system_alert add column escalated_version int;
