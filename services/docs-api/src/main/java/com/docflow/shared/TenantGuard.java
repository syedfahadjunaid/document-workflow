package com.docflow.shared;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Refuses every API call (403) whose token names no tenant, or a tenant this installation doesn't
 * serve, before any controller runs. Without it, such a user would just see empty lists (row-level
 * security), which is safe but confusing.
 */
@Configuration(proxyBeanMethods = false)
public class TenantGuard implements HandlerInterceptor, WebMvcConfigurer {

    private final Tenants tenants;

    public TenantGuard(Tenants tenants) {
        this.tenants = tenants;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return true; // Spring Security has already answered 401 for /api/**
        }
        String tenant = TokenClaims.tenant(TokenClaims.of(authentication)).orElseThrow(() -> new Errors.ForbiddenException(
                "no_tenant", "Your account isn't assigned to a company (no tenant_id). Ask an administrator."));
        if (tenants.find(tenant).isEmpty()) {
            throw new Errors.ForbiddenException("unknown_tenant", "Your company isn't set up in this installation.");
        }
        return true;
    }
}
