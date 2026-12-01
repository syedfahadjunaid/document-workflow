package com.docflow.shared;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.sql.PreparedStatement;
import java.util.Optional;
import org.hibernate.Session;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.TransactionDefinition;

/**
 * Row-level security, the application's half: every transaction starts by telling Postgres which
 * tenant it works for.
 *
 * <p>The tables have policies like {@code USING (tenant_id = current_setting('app.tenant_id', true))}
 * (see V1__schema.sql). This transaction manager runs
 * {@code SELECT set_config('app.tenant_id', 'acme', true)} right after {@code BEGIN}. The third
 * argument, {@code true}, makes the setting <em>local to the transaction</em>: at COMMIT or ROLLBACK
 * Postgres forgets it, so a pooled connection can never carry one request's tenant into the next.
 *
 * <p>Consequences worth knowing:
 * <ul>
 *   <li>Every query, JPA or plain SQL via {@code JdbcClient}, sees only the current tenant's rows,
 *       even one that forgets {@code WHERE tenant_id = ?}.</li>
 *   <li>Data access outside a transaction, or in a transaction with no tenant, sees nothing. That's
 *       why services are {@code @Transactional} and background jobs use {@link CurrentTenant#callAs}.</li>
 * </ul>
 *
 * <p>Defining this bean replaces Spring Boot's default JPA transaction manager.
 */
@Configuration(proxyBeanMethods = false)
public class TenantTransactionConfig {

    @Bean
    JpaTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
        return new TenantAwareTransactionManager(entityManagerFactory);
    }

    static class TenantAwareTransactionManager extends JpaTransactionManager {

        TenantAwareTransactionManager(EntityManagerFactory entityManagerFactory) {
            super(entityManagerFactory);
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            super.doBegin(transaction, definition);
            Optional<String> tenant = CurrentTenant.get();
            if (tenant.isEmpty()) {
                return; // e.g. Spring Session's own queries: only tables without row-level security
            }
            // The EntityManager (and its JDBC connection) that super.doBegin just bound to this
            // transaction; JdbcClient calls in the same transaction use the same connection.
            EntityManager entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(obtainEntityManagerFactory());
            if (entityManager == null) {
                throw new IllegalStateException("No transactional EntityManager after begin");
            }
            entityManager.unwrap(Session.class).doWork(connection -> {
                try (PreparedStatement statement = connection.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                    statement.setString(1, tenant.get());
                    statement.execute();
                }
            });
        }
    }
}
