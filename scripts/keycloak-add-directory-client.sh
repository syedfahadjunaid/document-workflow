#!/usr/bin/env bash
# One-off upgrade for a stack created before milestone 2: adds the "docflow-directory" client to the
# running Keycloak (a realm is only imported on Keycloak's first start, so docflow-realm.json changes
# don't reach an existing volume). Fresh stacks get the client from the realm import and don't need this.
#
# Run from the repository root, in Git Bash (PowerShell would add a BOM and CRLF that break kcadm):
#   ./scripts/keycloak-add-directory-client.sh
#
# All its roles are read-only; view-realm is what lets it list the members of a realm role.
# It reads KEYCLOAK_ADMIN_PASSWORD and KEYCLOAK_DIRECTORY_SECRET from .env (run scripts/init-env.ps1
# first so the second exists) and never prints them. Safe to run twice: an existing client is kept.
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash would otherwise rewrite /opt/keycloak/... into a Windows path

value() { grep "^$1=" .env | head -1 | cut -d= -f2-; }
ADMIN_PASSWORD="$(value KEYCLOAK_ADMIN_PASSWORD)"
DIRECTORY_SECRET="$(value KEYCLOAK_DIRECTORY_SECRET)"
[ -n "$DIRECTORY_SECRET" ] || { echo "KEYCLOAK_DIRECTORY_SECRET missing from .env: run scripts/init-env.ps1" >&2; exit 1; }

kcadm() { docker compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@"; }

printf '%s' "$ADMIN_PASSWORD" | docker compose exec -T keycloak sh -c \
  '/opt/keycloak/bin/kcadm.sh config credentials --server http://localhost:8080 --realm master --user admin --password "$(cat)"' >/dev/null

if kcadm get clients -r docflow -q clientId=docflow-directory --fields id | grep -q '"id"'; then
  echo "Client docflow-directory exists already."
else
  # The secret goes in through stdin, so it never appears in a command line or a file.
  printf '{"clientId":"docflow-directory","name":"DocFlow user directory (service account of the API)","enabled":true,
"publicClient":false,"clientAuthenticatorType":"client-secret","secret":"%s","standardFlowEnabled":false,
"directAccessGrantsEnabled":false,"implicitFlowEnabled":false,"serviceAccountsEnabled":true}' "$DIRECTORY_SECRET" \
    | kcadm create clients -r docflow -f - >/dev/null
  echo "Created client docflow-directory."
fi

kcadm add-roles -r docflow --uusername service-account-docflow-directory --cclientid realm-management \
  --rolename view-users --rolename query-users --rolename query-groups --rolename view-realm
echo "Its service account may read users, groups and role members (view-users, query-users, query-groups, view-realm)."

# Keycloak 26.4+ only accepts admin REST API calls with a token whose audience is the admin API;
# the realm's "kc-admin-api" client scope adds it. Make it a default scope of this client.
CLIENT_ID="$(kcadm get clients -r docflow -q clientId=docflow-directory --fields id --format csv --noquotes | tr -d '\r')"
SCOPE_ID="$(kcadm get client-scopes -r docflow --fields id,name --format csv --noquotes | tr -d '\r' | grep ',kc-admin-api$' | cut -d, -f1)"
kcadm update "clients/$CLIENT_ID/default-client-scopes/$SCOPE_ID" -r docflow
echo "Its tokens carry the admin API audience (client scope kc-admin-api)."
