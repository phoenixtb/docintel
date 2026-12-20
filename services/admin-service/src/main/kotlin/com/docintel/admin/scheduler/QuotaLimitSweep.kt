package com.docintel.admin.scheduler

import com.docintel.admin.service.QuotaLimitPublisher
import com.docintel.admin.tenant.TenantContext
import com.docintel.admin.tenant.TenantContextHolder
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * Rewrites every active tenant's quota limits to Redis at startup and then every
 * `docintel.quotas.publish-interval` (QuotaProperties): after a Redis restart without its data,
 * or a write that failed when a quota was changed, the limits are back within one interval.
 * Replicas write the same values, so running on each is harmless. Tests turn it off
 * (`docintel.quotas.sweep-enabled: false`) so that a sweep cannot overwrite what they set up.
 */
@Component
@ConditionalOnProperty(prefix = "docintel.quotas", name = ["sweep-enabled"], havingValue = "true", matchIfMissing = true)
class QuotaLimitSweep(private val publisher: QuotaLimitPublisher) {
    private val log = LoggerFactory.getLogger(javaClass)

    // The same key QuotaProperties binds; @Scheduled reads ISO-8601 durations.
    @Scheduled(initialDelay = 0, fixedDelayString = "\${docintel.quotas.publish-interval:PT5M}")
    fun sweep() {
        // No request is being served: without a role the connection's row-level security hides
        // every tenant row, and the sweep would publish nothing.
        TenantContextHolder.set(TenantContext(tenantId = "", userRole = "platform_admin", userId = "", callerKind = null))
        try {
            log.debug("Quota limits of {} tenant(s) published", publisher.publishAll())
        } catch (e: RuntimeException) {
            // Reading the tenants failed (PostgreSQL); the next sweep tries again.
            log.warn("Quota limits not published: {}", e.message)
        } finally {
            TenantContextHolder.clear()
        }
    }
}
