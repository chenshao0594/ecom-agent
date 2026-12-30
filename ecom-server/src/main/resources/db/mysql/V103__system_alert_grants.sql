grant select, update(scanned_at) on ecom.alert_scan to 'ecom_app'@'%';
grant select, insert, update(destination,is_current,ack_at,actor,note,delivery,attempts,due_at,lease_id,status_code,sent_at) on ecom.system_alert to 'ecom_app'@'%';
