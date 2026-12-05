#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

lab() { kubectl --context vault-poc -n vault-lab "$@"; }
vault_cli() {
  lab exec -i deployment/vault -- sh -c '
    export VAULT_ADDR=http://127.0.0.1:8200 VAULT_TOKEN="$VAULT_DEV_ROOT_TOKEN_ID"
    exec vault "$@"
  ' vault "$@"
}

issuer_password="$(openssl rand -hex 32)"
{
  printf "\\set issuer_password '%s'\n" "$issuer_password"
  cat db/vault-setup.sql
} | lab exec -i postgres-0 -- psql -X -U postgres -d vault_poc --single-transaction -v ON_ERROR_STOP=1

if ! vault_cli secrets list -format=json | python3 -c 'import json, sys; sys.exit("database/" not in json.load(sys.stdin))'; then
  vault_cli secrets enable database
fi

printf '%s' "$issuer_password" | vault_cli write database/config/project-postgres \
  plugin_name=postgresql-database-plugin \
  connection_url='postgresql://{{username}}:{{password}}@postgres:5432/vault_poc?sslmode=disable' \
  allowed_roles=project-app username=vault_issuer password=-

vault_cli write database/roles/project-app \
  db_name=project-postgres \
  creation_statements="$(cat vault/project-app-create.sql)" \
  revocation_statements="$(cat vault/project-app-revoke.sql)" \
  default_ttl=10m max_ttl=30m
