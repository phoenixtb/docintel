package com.docintel.admin.config

import com.docintel.admin.tenant.TenantScopeInterceptor
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Configuration
class WebMvcConfig(private val tenantScopeInterceptor: TenantScopeInterceptor) : WebMvcConfigurer {

    // No path pattern: the interceptor acts on any handler with a {tenantId} variable.
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(tenantScopeInterceptor)
    }
}
