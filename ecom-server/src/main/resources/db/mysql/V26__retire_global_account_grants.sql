-- The old table is retained for migration forensics. Runtime authentication only uses tenant-bound users.
revoke select, insert on ecom.account from 'ecom_app'@'%';
