package com.docintel.gateway.filter

import com.docintel.gateway.error.writeProblem
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.core.Ordered
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * A tenant's daily query quota (docs/contracts/quotas.md, docs/adr/0017-quotas.md).
 *
 * admin-service publishes each tenant's limit to the shared Redis; this filter counts the
 * tenant's queries of the UTC day there. One script reads the limit, counts the query and
 * gives the unit back when it is over, so two queries at once cannot both take the last unit.
 * A query that does not end in a 2xx (a body rag-service refuses, a backend failure) gets its
 * unit back: the quota counts answered queries.
 *
 * A quota is a limit on use, not an access rule (ADR-0012). No limit published, Redis failing
 * or silent for [redisTimeout]: the query goes on uncounted, and the metric says which. The
 * decision is taken before the query is passed on, so a failure further down the chain is
 * never read as a Redis failure.
 *
 * Document quotas are document-service's: only it can count a tenant's documents.
 */
@Component
class QuotaEnforcementFilter(
    private val redis: ReactiveStringRedisTemplate,
    private val clock: Clock,
    private val meters: MeterRegistry,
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
        if (req.method != HttpMethod.POST || req.uri.path !in QUERY_PATHS) return chain.filter(exchange)

        val now = clock.instant()
        val day = LocalDate.ofInstant(now, ZoneOffset.UTC)
        val renewsAt = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
        val countKey = dailyCountKey(tenantId, day)

        return redis.execute(COUNT, listOf(limitKey(tenantId), countKey), listOf(renewsAt.epochSecond.toString()))
            .next()
            .map(::decisionOf)
            .defaultIfEmpty(Decision.UNCHECKED)
            .timeout(redisTimeout)
            .onErrorResume { failure ->
                log.warn("Query quota not checked for tenant {}: Redis gave no answer ({})", tenantId, failure.javaClass.simpleName)
                Mono.just(Decision.UNCHECKED)
            }
            .flatMap { decision ->
                meters.counter(CHECKS_METRIC, "kind", "queries", "outcome", decision.outcome).increment()
                when (decision) {
                    Decision.REFUSED -> refuse(exchange, tenantId, now, renewsAt)
                    Decision.COUNTED -> chain.filter(exchange).doFinally { giveBackUnlessAnswered(exchange, countKey) }
                    else -> chain.filter(exchange)
                }
            }
    }

    /** A query that ended without a 2xx was not answered: its unit goes back. */
    private fun giveBackUnlessAnswered(exchange: ServerWebExchange, countKey: String) {
        if (exchange.response.statusCode?.is2xxSuccessful == true) return
        redis.opsForValue().decrement(countKey)
            .timeout(redisTimeout)
            .subscribe({}, { failure -> log.warn("Query quota unit not given back ({})", failure.javaClass.simpleName) })
    }

    private fun refuse(exchange: ServerWebExchange, tenantId: String, now: Instant, renewsAt: Instant): Mono<Void> {
        log.info("Daily query quota of tenant {} used up", tenantId)
        val seconds = Duration.between(now, renewsAt).toSeconds().coerceAtLeast(1)
        exchange.response.headers.set(HttpHeaders.RETRY_AFTER, seconds.toString())
        return writeProblem(
            exchange,
            HttpStatus.TOO_MANY_REQUESTS,
            "QUOTA_EXCEEDED",
            "The tenant's daily query quota is used up; it renews at 00:00 UTC.",
        )
    }

    private enum class Decision(val outcome: String) {
        COUNTED("counted"),
        REFUSED("refused"),
        NO_LIMIT("no_limit"),
        UNCHECKED("unchecked"),
    }

    private fun decisionOf(result: Long): Decision = when {
        result >= 0 -> Decision.COUNTED
        result == NO_LIMIT -> Decision.NO_LIMIT
        else -> Decision.REFUSED
    }

    override fun getOrder(): Int = -97

    companion object {
        val QUERY_PATHS = setOf("/api/v1/query", "/api/v1/query/stream")
        const val CHECKS_METRIC = "docintel.quota.checks"
        private const val NO_LIMIT = -1L

        fun limitKey(tenantId: String) = "quota:$tenantId:limit:queries_per_day"
        fun dailyCountKey(tenantId: String, day: LocalDate) = "quota:$tenantId:queries:$day"

        /**
         * KEYS[1] the limit, KEYS[2] the day's count; ARGV[1] when the day ends (epoch seconds).
         * Returns the count after this query, -1 without a limit, -2 when the quota is used up.
         */
        private val COUNT: RedisScript<Long> = RedisScript.of(
            """
            local limit = tonumber(redis.call('GET', KEYS[1]))
            if not limit then return -1 end
            local count = redis.call('INCR', KEYS[2])
            if count == 1 then redis.call('EXPIREAT', KEYS[2], ARGV[1]) end
            if count > limit then
              redis.call('DECR', KEYS[2])
              return -2
            end
            return count
            """.trimIndent(),
            Long::class.javaObjectType,
        )
    }
}
