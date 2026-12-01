"""Generates docflow-realm.json, the Keycloak realm imported on Keycloak's first start.

Edit this file, then run from the repository root:

    python infra/keycloak/make_realm.py infra/keycloak/docflow-realm.json

A running Keycloak doesn't re-import: change it with kcadm too (see AGENTS.md), or start over with
"docker compose down -v".
"""
import json
import sys

CLAIM_FLAGS = {"id.token.claim": "true", "access.token.claim": "true", "userinfo.token.claim": "true",
               "introspection.token.claim": "true"}


def mapper_claims():
    return [
        {"name": "realm roles as 'roles'", "protocol": "openid-connect",
         "protocolMapper": "oidc-usermodel-realm-role-mapper",
         "config": {"claim.name": "roles", "multivalued": "true", "jsonType.label": "String", **CLAIM_FLAGS}},
        {"name": "group names as 'groups'", "protocol": "openid-connect",
         "protocolMapper": "oidc-group-membership-mapper",
         "config": {"claim.name": "groups", "full.path": "false", **CLAIM_FLAGS}},
        {"name": "tenant_id", "protocol": "openid-connect", "protocolMapper": "oidc-usermodel-attribute-mapper",
         "config": {"user.attribute": "tenant_id", "claim.name": "tenant_id", "jsonType.label": "String", **CLAIM_FLAGS}},
        {"name": "manager", "protocol": "openid-connect", "protocolMapper": "oidc-usermodel-attribute-mapper",
         "config": {"user.attribute": "manager", "claim.name": "manager", "jsonType.label": "String", **CLAIM_FLAGS}},
        {"name": "docflow-api audience", "protocol": "openid-connect", "protocolMapper": "oidc-audience-mapper",
         "config": {"included.custom.audience": "docflow-api", "access.token.claim": "true",
                    "id.token.claim": "false", "introspection.token.claim": "true"}},
    ]


def user(username, first, last, tenant, roles=(), groups=(), manager=None):
    attrs = {"tenant_id": [tenant]}
    if manager:
        attrs["manager"] = [manager]
    return {"username": username, "enabled": True, "email": f"{username}@{tenant}.test", "emailVerified": True,
            "firstName": first, "lastName": last, "attributes": attrs,
            "credentials": [{"type": "password", "value": "${DEMO_USER_PASSWORD}", "temporary": False}],
            "realmRoles": list(roles), "groups": [f"/{g}" for g in groups]}


def up_attribute(name, required=False, validations=None):
    attribute = {"name": name, "displayName": "${" + name + "}", "validations": validations or {},
                 "permissions": {"view": ["admin", "user"], "edit": ["admin", "user"]}, "multivalued": False}
    if required:
        attribute["required"] = {"roles": ["user"]}
    return attribute


UP_CONFIG = {
    "attributes": [
        up_attribute("username", validations={"length": {"min": 3, "max": 255}, "username-prohibited-characters": {},
                                              "up-username-not-idn-homograph": {}}),
        up_attribute("email", True, {"email": {}, "length": {"max": 255}}),
        up_attribute("firstName", True, {"length": {"max": 255}, "person-name-prohibited-characters": {}}),
        up_attribute("lastName", True, {"length": {"max": 255}, "person-name-prohibited-characters": {}}),
    ],
    "groups": [{"name": "user-metadata", "displayHeader": "User metadata",
                "displayDescription": "Attributes, which refer to user metadata"}],
    # tenant_id and manager are "unmanaged" attributes that only an administrator may edit: a user
    # must never be able to move themselves into another tenant.
    "unmanagedAttributePolicy": "ADMIN_EDIT",
}

REALM = {
    "realm": "docflow",
    "displayName": "DocFlow (local development)",
    "enabled": True,
    "sslRequired": "external",
    "registrationAllowed": False,
    "loginWithEmailAllowed": True,
    "resetPasswordAllowed": False,
    "editUsernameAllowed": False,
    "bruteForceProtected": True,
    "failureFactor": 5,
    "permanentLockout": False,
    "accessTokenLifespan": 300,
    "ssoSessionIdleTimeout": 1800,
    "ssoSessionMaxLifespan": 36000,
    "revokeRefreshToken": False,
    "passwordPolicy": "length(12) and notUsername and notEmail",
    "roles": {"realm": [
        {"name": "ADMIN",
         "description": "Tenant administrator: root folders and every folder's permissions; sees everything in the tenant"},
        {"name": "AUDITOR", "description": "Reads the tenant's whole audit trail"},
        {"name": "DIRECTOR",
         "description": "Approver in review workflows; usable as a ROLE principal in folder permissions"},
    ]},
    "groups": [{"name": "legal"}, {"name": "finance"}, {"name": "directors"}],
    "components": {"org.keycloak.userprofile.UserProfileProvider": [
        {"providerId": "declarative-user-profile", "subComponents": {},
         "config": {"kc.user.profile.config": [json.dumps(UP_CONFIG)]}}]},
    "clients": [
        {"clientId": "docflow-web",
         "name": "DocFlow web app (the API is its own backend-for-frontend; confidential client, code + PKCE)",
         "description": "The browser only gets an HttpOnly session cookie; tokens stay in the API's server-side "
                        "session. The secret comes from KEYCLOAK_CLIENT_SECRET in .env when the realm is imported.",
         "enabled": True, "publicClient": False, "clientAuthenticatorType": "client-secret",
         "secret": "${KEYCLOAK_CLIENT_SECRET}",
         "standardFlowEnabled": True, "directAccessGrantsEnabled": False, "implicitFlowEnabled": False,
         "serviceAccountsEnabled": False,
         "redirectUris": ["http://localhost:5980/login/oauth2/code/keycloak"], "webOrigins": [],
         "attributes": {"pkce.code.challenge.method": "S256", "post.logout.redirect.uris": "http://localhost:5980/"},
         "protocolMappers": mapper_claims()},
        {"clientId": "docflow-directory",
         "name": "DocFlow user directory (service account of the API)",
         "description": "The API reads groups, role members, managers and email addresses through the admin REST API "
                        "with this client's service account (read-only realm-management roles). The secret comes from "
                        "KEYCLOAK_DIRECTORY_SECRET in .env when the realm is imported.",
         "enabled": True, "publicClient": False, "clientAuthenticatorType": "client-secret",
         "secret": "${KEYCLOAK_DIRECTORY_SECRET}",
         "standardFlowEnabled": False, "directAccessGrantsEnabled": False, "implicitFlowEnabled": False,
         "serviceAccountsEnabled": True, "protocolMappers": [],
         # roles: its realm-management roles go into the token. kc-admin-api: Keycloak 26.4+ only
         # accepts admin REST API calls with a token whose audience is the admin API (this scope adds it).
         "defaultClientScopes": ["basic", "roles", "kc-admin-api"], "optionalClientScopes": []},
        {"clientId": "docflow-cli",
         "name": "LOCAL DEV ONLY - password grant for the demo scripts and Swagger UI. Never enable in production.",
         "description": "Public client with direct access grants, so scripts can sign in demo users. The web app "
                        "uses its own confidential client (code flow + PKCE).",
         "enabled": True, "publicClient": True, "standardFlowEnabled": False, "directAccessGrantsEnabled": True,
         "implicitFlowEnabled": False, "serviceAccountsEnabled": False, "protocolMappers": mapper_claims()},
    ],
    "users": [
        user("alice", "Alice", "Admin", "acme", roles=["ADMIN"]),
        user("fred", "Fred", "Finance", "acme", groups=["finance"], manager="dora"),
        user("liam", "Liam", "Legal", "acme", groups=["legal"], manager="dora"),
        user("lena", "Lena", "Legal", "acme", groups=["legal"], manager="dora"),
        user("dora", "Dora", "Director", "acme", roles=["DIRECTOR"], groups=["directors"]),
        user("audrey", "Audrey", "Auditor", "acme", roles=["AUDITOR"]),
        user("gary", "Gary", "Globex-Admin", "globex", roles=["ADMIN"]),
        user("gwen", "Gwen", "Globex-Finance", "globex", groups=["finance"], manager="gary"),
        # The directory client's service account: may read users, groups and role members (listing a
        # role's members needs view-realm, read-only), nothing else.
        {"username": "service-account-docflow-directory", "enabled": True, "serviceAccountClientId": "docflow-directory",
         "clientRoles": {"realm-management": ["view-users", "query-users", "query-groups", "view-realm"]}},
    ],
}

with open(sys.argv[1], "w", encoding="utf-8", newline="\n") as f:
    json.dump(REALM, f, indent=2)
    f.write("\n")
