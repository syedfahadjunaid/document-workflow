package com.docflow.shared;

import org.hibernate.context.spi.CurrentTenantIdentifierResolver;

/**
 * Tells Hibernate which tenant the current request belongs to.
 *
 * <p>Together with {@code @TenantId} on an entity field, Hibernate then:
 * <ul>
 *   <li>adds {@code WHERE tenant_id = ?} to every query and lookup for that entity, and</li>
 *   <li>fills in {@code tenant_id} automatically on insert.</li>
 * </ul>
 * This is the application-level layer; row-level security in Postgres is the one that also
 * covers native SQL (see {@link TenantTransactionConfig}).
 *
 * <p>Instantiated by Hibernate itself (named in application.yml), so it has no Spring dependencies.
 */
public class TenantIdentifierResolver implements CurrentTenantIdentifierResolver<String> {

    /**
     * Used when there is no tenant (e.g. app startup). It matches no rows, so the failure mode
     * is "sees nothing", never "sees everything".
     */
    static final String NO_TENANT = "__no_tenant__";

    @Override
    public String resolveCurrentTenantIdentifier() {
        return CurrentTenant.get().orElse(NO_TENANT);
    }

    @Override
    public boolean validateExistingCurrentSessions() {
        return false;
    }
}
