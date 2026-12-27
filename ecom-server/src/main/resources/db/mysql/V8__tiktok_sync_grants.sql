grant select, insert, update on ecom.platform_connection to 'ecom_app'@'%';
grant select, insert, update on ecom.platform_sync to 'ecom_app'@'%';
grant select, insert on ecom.platform_page to 'ecom_app'@'%';
grant select, insert, update on ecom.platform_order to 'ecom_app'@'%';
grant select, insert on ecom.platform_stock to 'ecom_app'@'%';
grant select, insert on ecom.platform_recon to 'ecom_app'@'%';
grant select, insert on ecom.platform_difference to 'ecom_app'@'%';
grant select, insert on ecom.platform_review to 'ecom_app'@'%';
grant update(summary) on ecom.platform_recon to 'ecom_app'@'%';
