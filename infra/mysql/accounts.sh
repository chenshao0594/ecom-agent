# Sourced by the official MySQL entrypoint on an empty data directory.
# The password is an SQL string literal with backslash interpretation disabled.
app_password_sql=$(printf '%s' "$DATABASE_PASSWORD" | sed "s/'/''/g")
docker_process_sql <<EOSQL
SET SESSION sql_mode='NO_BACKSLASH_ESCAPES';
CREATE USER 'ecom_app'@'%' IDENTIFIED BY '${app_password_sql}';
GRANT ALL PRIVILEGES ON ecom.* TO 'ecom_owner'@'%' WITH GRANT OPTION;
EOSQL
unset app_password_sql
