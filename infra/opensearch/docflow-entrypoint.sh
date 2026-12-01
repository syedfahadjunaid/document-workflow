#!/bin/bash
# Writes DocFlow's two OpenSearch users into the security configuration, then hands over to the
# image's own entrypoint (which installs the demo TLS certificates for node-to-node traffic and
# starts OpenSearch).
#
#   admin    every permission; password OPENSEARCH_INITIAL_ADMIN_PASSWORD (from .env)
#   docflow  role docflow_app: DocFlow's indices only; password DOCFLOW_OPENSEARCH_PASSWORD (from .env)
#
# OpenSearch copies these files into its security index on the FIRST start only (empty data
# volume). Later starts keep the users and passwords stored there, like Postgres and Keycloak.
# The passwords are hashed with BCrypt here and never written anywhere in clear text.
set -euo pipefail

: "${OPENSEARCH_INITIAL_ADMIN_PASSWORD:?missing: run scripts/init-env.ps1}"
: "${DOCFLOW_OPENSEARCH_PASSWORD:?missing: run scripts/init-env.ps1}"

# -env reads the password from the named variable, so it never appears in the process list.
hash_of() {
    plugins/opensearch-security/tools/hash.sh -env "$1" | tail -n 1
}

cat > config/opensearch-security/internal_users.yml <<EOF
_meta:
  type: "internalusers"
  config_version: 2

admin:
  hash: "$(hash_of OPENSEARCH_INITIAL_ADMIN_PASSWORD)"
  reserved: true
  backend_roles: ["admin"]
  description: "Administrator: every permission (OPENSEARCH_ADMIN_PASSWORD in .env)"

docflow:
  hash: "$(hash_of DOCFLOW_OPENSEARCH_PASSWORD)"
  reserved: true
  description: "The DocFlow API: its own indices and aliases only (role docflow_app)"
EOF

exec ./opensearch-docker-entrypoint.sh "$@"
