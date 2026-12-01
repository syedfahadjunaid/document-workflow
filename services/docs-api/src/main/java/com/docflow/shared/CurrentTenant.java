package com.docflow.shared;

import java.util.Optional;

/**
 * The tenant the current piece of work belongs to, bound explicitly for exactly as long as that
 * work runs:
 *
 * <ul>
 *   <li>for an API request, by {@link TenantRequestFilter}, from the signed-in user's {@code tenant_id}
 *       claim, after Spring Security has authenticated the request;</li>
 *   <li>for background jobs, which have no user, by {@link #callAs} / {@link #runAs}.</li>
 * </ul>
 *
 * Two places ask: {@link TenantTransactionConfig} (at the start of every transaction it tells
 * Postgres the tenant, and the row-level security policies do the rest) and
 * {@link TenantIdentifierResolver} (Hibernate's {@code @TenantId} filter).
 *
 * <p>The tenant is a {@link ScopedValue} (Java 25): bound for the duration of a call, invisible
 * outside it, so it can't leak into later work on the same (virtual or pooled) thread the way a
 * forgotten ThreadLocal can.
 *
 * <p>Why not simply read the security context here? Loading a browser's security context reads
 * its session from Postgres, in a transaction; starting that transaction asks for the tenant; asking
 * would load the security context again... an endless loop (it happened). An explicit binding
 * never reaches back into Spring Security.
 */
public final class CurrentTenant {

    private static final ScopedValue<String> TENANT = ScopedValue.newInstance();

    private CurrentTenant() {}

    public static Optional<String> get() {
        return TENANT.isBound() ? Optional.of(TENANT.get()) : Optional.empty();
    }

    /** Runs {@code work} as {@code tenantId}: its transactions only see that tenant's rows. */
    public static <T, X extends Throwable> T callAs(String tenantId, ScopedValue.CallableOp<T, X> work) throws X {
        return ScopedValue.where(TENANT, tenantId).call(work);
    }

    public static void runAs(String tenantId, Runnable work) {
        ScopedValue.where(TENANT, tenantId).run(work);
    }
}
