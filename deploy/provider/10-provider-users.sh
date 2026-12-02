#!/bin/bash
set -euo pipefail
for value in "$PROVIDER_MIGRATION_PASSWORD" "$PROVIDER_APP_PASSWORD"; do
  [[ "$value" =~ ^[a-f0-9]{64}$ ]] || { echo "Provider passwords must be generated 64-character hex values" >&2; exit 1; }
done
export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"
mysql --protocol=socket -uroot <<SQL
CREATE USER 'provider_migrator'@'%' IDENTIFIED BY '${PROVIDER_MIGRATION_PASSWORD}';
CREATE USER 'provider_app'@'%' IDENTIFIED BY '${PROVIDER_APP_PASSWORD}';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES ON commerceflow_provider.* TO 'provider_migrator'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON commerceflow_provider.* TO 'provider_app'@'%';
SQL
unset MYSQL_PWD
