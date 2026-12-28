grant select, insert, update on ecom.system_tenant to 'ecom_app'@'%';
grant select, insert, update on ecom.system_users to 'ecom_app'@'%';
grant select, insert, update, delete on ecom.system_oauth2_session to 'ecom_app'@'%';
grant select, insert on ecom.system_login_log to 'ecom_app'@'%';
