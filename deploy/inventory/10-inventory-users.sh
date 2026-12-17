#!/bin/bash
set -euo pipefail
for password in "$INVENTORY_MIGRATION_PASSWORD" "$INVENTORY_APP_PASSWORD"; do
  [[ "$password" =~ ^[a-f0-9]{64}$ ]] || { echo "Generate 64-character hex inventory passwords" >&2; exit 1; }
done
export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"
mysql --protocol=socket -uroot <<SQL
CREATE USER 'inventory_migrator'@'%' IDENTIFIED BY '${INVENTORY_MIGRATION_PASSWORD}';
CREATE USER 'inventory_app'@'%' IDENTIFIED BY '${INVENTORY_APP_PASSWORD}';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES ON commerceflow_inventory.* TO 'inventory_migrator'@'%';
GRANT SELECT, INSERT, UPDATE ON commerceflow_inventory.* TO 'inventory_app'@'%';
SQL
unset MYSQL_PWD
