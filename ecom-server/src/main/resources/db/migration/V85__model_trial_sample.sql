alter table model_trial add column sample_id varchar(64);
alter table model_trial add constraint fk_trial_sample foreign key(tenant,sample_id) references industry_sample(tenant,id);
