package com.docflow.shared;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The tenants (companies) this installation serves, from the {@code tenants} table, cached for a
 * minute: it is read on every API call and changes about never.
 *
 * <p>The table has no row-level security (it's the list of tenants, not a tenant's data), so it
 * can be read without a tenant.
 */
@Component
public class Tenants {

    public record Tenant(String id, String name) {}

    private static final Duration REFRESH_AFTER = Duration.ofMinutes(1);

    private final JdbcClient jdbc;
    private final Clock clock;
    private volatile Map<String, Tenant> byId = Map.of();
    private volatile Instant loadedAt = Instant.MIN;

    public Tenants(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Optional<Tenant> find(String id) {
        Tenant tenant = current().get(id);
        if (tenant == null && loadedAt.isBefore(clock.instant().minusSeconds(5))) {
            tenant = reload().get(id); // a tenant added a moment ago shouldn't wait a minute
        }
        return Optional.ofNullable(tenant);
    }

    public List<Tenant> all() {
        return List.copyOf(current().values());
    }

    private Map<String, Tenant> current() {
        Instant now = clock.instant();
        return loadedAt.plus(REFRESH_AFTER).isBefore(now) || loadedAt.isAfter(now) ? reload() : byId;
    }

    private synchronized Map<String, Tenant> reload() {
        Map<String, Tenant> loaded = jdbc.sql("SELECT id, name FROM tenants ORDER BY id")
                .query((rs, row) -> new Tenant(rs.getString("id"), rs.getString("name")))
                .list().stream()
                .collect(Collectors.toUnmodifiableMap(Tenant::id, Function.identity()));
        byId = loaded;
        loadedAt = clock.instant();
        return loaded;
    }
}
