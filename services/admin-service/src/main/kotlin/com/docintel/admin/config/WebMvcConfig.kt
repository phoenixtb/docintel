package com.docintel.admin.config

import com.docintel.admin.tenant.PlatformOnlyInterceptor
import com.docintel.admin.tenant.TenantScopeInterceptor
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Configuration
class WebMvcConfig(
    private val platformOnlyInterceptor: PlatformOnlyInterceptor,
    private val tenantScopeInterceptor: TenantScopeInterceptor,
) : WebMvcConfigurer {

    // No path patterns: each interceptor acts on handler metadata (@PlatformOnly, a {tenantId}
    // variable). The platform check runs first, so a platform-only handler with a tenant in its
    // path (PUT/DELETE /tenants/{tenantId}) refuses a tenant admin as PLATFORM_ADMIN_REQUIRED.
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(platformOnlyInterceptor).order(0)
        registry.addInterceptor(tenantScopeInterceptor).order(1)
    }
}
