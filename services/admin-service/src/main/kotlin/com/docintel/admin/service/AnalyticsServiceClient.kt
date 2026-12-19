package com.docintel.admin.service

import io.micrometer.observation.ObservationRegistry
import com.docintel.admin.dto.TenantQueryStats
import com.docintel.identity.ServiceTokenSigner
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate

/**
 * Internal HTTP client for analytics-service (ClickHouse backend).
 *
 * Reads return safe zeroes when analytics-service is unavailable so admin dashboards do not
 * fail due to an analytics outage; the removal of a tenant's data does not hide a failure.
 *
 * The tenant of a call travels in the service token only: analytics-service acts on the
 * tenant the token was signed for, so the paths name none.
 */
@Service
class AnalyticsServiceClient(
    @Value("\${analytics-service.url:http://analytics-service:8001}") private val analyticsUrl: String,
    private val serviceTokenSigner: ServiceTokenSigner,
    // The registry makes each call an observation: with tracing on it is a client span and the
    // call carries `traceparent`, so the callee's spans join this trace. Tests pass none.
    observations: ObservationRegistry = ObservationRegistry.NOOP,
) {
    private val log = LoggerFactory.getLogger(AnalyticsServiceClient::class.java)
    private val rest = RestTemplate(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(3_000)
        setReadTimeout(10_000)
    }).apply { observationRegistry = observations }

    /** Headers of one call: a service token signed for this request, this tenant and analytics-service. */
    private fun headers(tenantId: String): HttpHeaders = HttpHeaders().apply {
        set("X-Internal-Service-Token", serviceTokenSigner.sign(ANALYTICS_SERVICE, tenantId))
        MDC.get("requestId")?.let { set("X-Request-Id", it) }
    }

    private companion object {
        /** The audience of the tokens this client signs. */
        const val ANALYTICS_SERVICE = "analytics-service"
    }

    fun getTenantStats(tenantId: String): TenantQueryStats {
        return try {
            val response = rest.exchange(
                "$analyticsUrl/internal/analytics/tenant/stats",
                HttpMethod.GET,
                HttpEntity<Void>(headers(tenantId)),
                Map::class.java,
            )
            val body = response.body ?: emptyMap<Any, Any>()
            TenantQueryStats(
                totalQueries   = (body["totalQueries"]   as? Number)?.toLong()   ?: 0L,
                queriesLast24h = (body["queriesLast24h"] as? Number)?.toLong()   ?: 0L,
                cacheHitRate   = (body["cacheHitRate"]   as? Number)?.toDouble() ?: 0.0,
            )
        } catch (e: Exception) {
            log.debug("Analytics service unavailable for tenant {}: {} — returning zeroes", tenantId, e.message)
            TenantQueryStats()
        }
    }

    /**
     * Removes the tenant's analytics rows. Returns only when analytics-service confirmed the
     * removal; a failure and a removal still running (503) are thrown, and the call is safe
     * to repeat.
     */
    fun deleteTenantData(tenantId: String) {
        rest.exchange(
            "$analyticsUrl/internal/analytics/tenant",
            HttpMethod.DELETE,
            HttpEntity<Void>(headers(tenantId)),
            Void::class.java,
        )
        log.info("Deleted analytics data for tenant {}", tenantId)
    }
}
