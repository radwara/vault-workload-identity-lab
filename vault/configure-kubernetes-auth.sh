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

lab apply -f k8s/vault-token-review.yaml
auth_methods="$(vault_cli auth list -format=json)"
if ! python3 -c 'import json, sys; sys.exit("kubernetes/" not in json.load(sys.stdin))' <<< "$auth_methods"; then
  vault_cli auth enable kubernetes
fi
vault_cli write auth/kubernetes/config kubernetes_host=https://kubernetes.default.svc
vault_cli policy write project-app - < vault/project-app.hcl
vault_cli write auth/kubernetes/role/project-app \
  bound_service_account_names=project-app \
  bound_service_account_namespaces=vault-lab \
  audience=vault \
  token_policies=project-app token_ttl=15m
