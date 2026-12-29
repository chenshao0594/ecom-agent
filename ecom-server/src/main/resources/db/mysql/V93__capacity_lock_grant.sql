-- Locking reads require write permission. Keep the limits and the original publisher immutable.
grant update(replaced_at) on ecom.model_capacity to 'ecom_app'@'%';
