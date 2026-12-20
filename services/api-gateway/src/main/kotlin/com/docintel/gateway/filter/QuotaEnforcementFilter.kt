package com.docintel.gateway.filter

import com.docintel.gateway.error.writeProblem
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.core.Ordered
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.time.Duration
import java.time.LocalDate

/**
 * Quota enforcement filter using Redis counters.
 *
 * Enforces per-tenant quotas stored in PostgreSQL (quota_documents, quota_queries_per_day).
 * Redis counters are incremented on each qualifying request and compared against quota limits
 * stored in Redis (written by admin-service on tenant creation/update).
 *
 * Keys:
 *   quota:{tenant_id}:limit:documents        → max document count (set by admin-service)
 *   quota:{tenant_id}:doc_count              → current document count
 *   quota:{tenant_id}:limit:queries_per_day  → max daily queries (set by admin-service)
 *   quota:{tenant_id}:daily_queries:{date}   → today's query count (TTL = end of day)
 *
 * A quota is a limit on use, not an access rule. When Redis does not answer within
 * [redisTimeout], or fails, the request goes on uncounted and the outage is logged: the same
 * choice the rate limiter makes, and what keeps an upload possible while Redis is down (its
 * event waits in document-service's outbox). The decision is taken before the request is
 * passed on, so a failure further down the chain is never read as a Redis failure.
 */
@Component
class QuotaEnforcementFilter(
    private val redis: ReactiveStringRedisTemplate,
    @Value("\${docintel.quota.redis-timeout:1s}") private val redisTimeout: Duration,
) : GlobalFilter, Ordered {

    private val log = LoggerFactory.getLogger(javaClass)

    init {
        // Zero or less would time every check out at once: no quota would ever be enforced.
        require(!redisTimeout.isZero && !redisTimeout.isNegative) {
            "docintel.quota.redis-timeout must be positive, is $redisTimeout"
        }
    }

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        val req = exchange.request
        val tenantId = req.headers.getFirst(TenantFilter.TENANT_HEADER) ?: return chain.filter(exchange)
        val path = req.uri.path
        val method = req.method

        val exceeded: Mono<String> = when {
            // An upload only: a reprocess or a cleanup adds no document.
            method == HttpMethod.POST && path == "/api/v1/documents" -> documentQuotaExceeded(tenantId)
            method == HttpMethod.POST && (path == "/api/v1/query" || path == "/api/v1/query/stream") ->
                queryQuotaExceeded(tenantId)
            else -> return chain.filter(exchange)
        }
        return exceeded
            .timeout(redisTimeout)
            .onErrorResume { failure ->
                log.warn("Quota not checked for tenant {}: Redis gave no answer ({})", tenantId, failure.javaClass.simpleName)
                Mono.just(WITHIN)
            }
            .flatMap { message ->
                if (message == WITHIN) chain.filter(exchange) else tooManyRequests(exchange, message)
            }
    }

    /** The refusal's message, or [WITHIN]. */
    private fun documentQuotaExceeded(tenantId: String): Mono<String> {
        val limitKey = "quota:$tenantId:limit:documents"
        val countKey = "quota:$tenantId:doc_count"

        return redis.opsForValue().get(limitKey)
            .flatMap { limitStr ->
                val limit = limitStr?.toLongOrNull() ?: return@flatMap Mono.just(WITHIN)
                redis.opsForValue().get(countKey).defaultIfEmpty("0")
                    .map { countStr ->
                        val count = countStr.toLongOrNull() ?: 0L
                        if (count >= limit) {
                            log.warn("Document quota exceeded for tenant {}: {}/{}", tenantId, count, limit)
                            "Document quota exceeded"
                        } else {
                            WITHIN
                        }
                    }
            }
            .defaultIfEmpty(WITHIN)
    }

    /** The refusal's message, or [WITHIN]. Counts the query. */
    private fun queryQuotaExceeded(tenantId: String): Mono<String> {
        val limitKey = "quota:$tenantId:limit:queries_per_day"
        val today = LocalDate.now().toString()
        val countKey = "quota:$tenantId:daily_queries:$today"

        return redis.opsForValue().get(limitKey)
            .flatMap { limitStr ->
                val limit = limitStr?.toLongOrNull() ?: return@flatMap Mono.just(WITHIN)
                redis.opsForValue().increment(countKey)
                    .map { newCount ->
                        if (newCount == 1L) {
                            // First query today: set TTL to end of day (approx 24h)
                            redis.expire(countKey, Duration.ofHours(25)).subscribe()
                        }
                        if (newCount > limit) {
                            log.warn("Daily query quota exceeded for tenant {}: {}/{}", tenantId, newCount, limit)
                            // Decrement back since we over-counted
                            redis.opsForValue().decrement(countKey).subscribe()
                            "Daily query quota exceeded"
                        } else {
                            WITHIN
                        }
                    }
            }
            .defaultIfEmpty(WITHIN)
    }

    private fun tooManyRequests(exchange: ServerWebExchange, message: String): Mono<Void> {
        exchange.response.headers.add("X-Quota-Exceeded", message)
        return writeProblem(exchange, HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", message)
    }

    override fun getOrder(): Int = -97

    private companion object {
        const val WITHIN = ""
    }
}
