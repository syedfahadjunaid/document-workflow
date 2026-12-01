package com.docflow.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Binds the request's tenant ({@link CurrentTenant}) for everything after Spring Security: the
 * controllers, services and their transactions. Registered as the last filter, so the user is
 * already authenticated when it reads the {@code tenant_id} claim.
 *
 * <p>Work that happens earlier in the filter chain (Spring Session loading and saving the browser
 * session) runs without a tenant, which is right: the session tables aren't tenant data and have
 * no row-level security.
 */
public class TenantRequestFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<String> tenant = TokenClaims.tenant(TokenClaims.of(SecurityContextHolder.getContext().getAuthentication()));
        if (tenant.isEmpty()) {
            chain.doFilter(request, response); // anonymous, or no tenant claim (TenantGuard answers 403 for /api/**)
            return;
        }
        try {
            CurrentTenant.callAs(tenant.get(), () -> {
                chain.doFilter(request, response);
                return null;
            });
        } catch (ServletException | IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ServletException(e); // can't happen: the chain only throws the types above
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Registration {

        @Bean
        FilterRegistrationBean<TenantRequestFilter> tenantRequestFilter() {
            FilterRegistrationBean<TenantRequestFilter> registration = new FilterRegistrationBean<>(new TenantRequestFilter());
            registration.setOrder(Ordered.LOWEST_PRECEDENCE); // after Spring Security (and everything else)
            return registration;
        }
    }
}
