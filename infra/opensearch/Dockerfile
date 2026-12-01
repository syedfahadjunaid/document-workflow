# OpenSearch for DocFlow: the official image with only the security plugin kept, and DocFlow's own
# users and roles in place of the demo ones (whose passwords are public: admin/admin-style accounts
# such as "readall" and "kibanaserver" ship with the image).
#
# Used by docker-compose.yml and by the integration tests (Testcontainers builds this same file),
# so the tests run against the same users, roles and permissions as the stack.
FROM opensearchproject/opensearch:3.10.0

# Every bundled plugin except security: a faster start, less memory, less to patch. A plugin that
# others extend can only be removed after them, so go round until only security is left.
RUN for pass in 1 2 3 4 5 6; do \
        for plugin in $(bin/opensearch-plugin list); do \
            [ "$plugin" = opensearch-security ] || bin/opensearch-plugin remove "$plugin" > /dev/null 2>&1 || true; \
        done; \
    done; \
    test "$(bin/opensearch-plugin list)" = "opensearch-security"

# Roles and role mappings (the users and their password hashes are written at start-up, see below).
COPY --chown=1000:1000 security/roles.yml security/roles_mapping.yml config/opensearch-security/
# (chmod in a RUN, not COPY --chmod: Testcontainers builds with Docker's classic builder, which lacks it)
COPY --chown=1000:1000 docflow-entrypoint.sh ./
RUN chmod 0755 docflow-entrypoint.sh

# The base image already runs as this user ("opensearch"); said explicitly for scanners and readers.
USER 1000:1000
ENTRYPOINT ["./docflow-entrypoint.sh"]
CMD ["opensearch"]
