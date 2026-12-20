package com.docintel.admin.service

import com.docintel.admin.config.QuotaProperties
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.connection.RedisStringCommands
import org.springframework.data.redis.core.RedisCallback
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.types.Expiration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

/**
 * Copies tenants' quota limits from `admin.tenants` to the shared Redis, the only place the
 * gateway (queries per day) and document-service (documents) read them from
 * (docs/contracts/quotas.md, docs/adr/0017-quotas.md).
 *
 * PostgreSQL stays the source: a limit missing from Redis means no limit is enforced, never a
 * refusal, so a failed write is logged and repaired by the next sweep. Only ACTIVE tenants are
 * written; a deleted tenant's keys run out with their TTL.
 */
@Service
class QuotaLimitPublisher(
    private val jdbcTemplate: JdbcTemplate,
    private val redis: StringRedisTemplate,
    private val properties: QuotaProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * One tenant's limits, after a change; false when they could not be read or written (the
     * sweep retries). Never throws: the change it follows is already committed.
     */
    fun publish(tenantId: String): Boolean = try {
        write(limits("AND id = ?", tenantId))
    } catch (e: DataAccessException) {
        log.warn("Quota limits of tenant {} not read: {}", tenantId, e.message)
        false
    }

    /** Every active tenant's limits; returns how many tenants were written, 0 when Redis refused. */
    fun publishAll(): Int {
        val all = limits("")
        return if (write(all)) all.size else 0
    }

    private fun limits(filter: String, vararg args: Any): List<TenantLimits> = jdbcTemplate.query(
        "SELECT id, quota_documents, quota_queries_per_day FROM tenants WHERE status = 'ACTIVE' $filter",
        { rs, _ -> TenantLimits(rs.getString("id"), rs.getInt("quota_documents"), rs.getInt("quota_queries_per_day")) },
        *args,
    )

    private fun write(limits: List<TenantLimits>): Boolean {
        if (limits.isEmpty()) return true
        val expiration = Expiration.from(properties.limitTtl)
        return try {
            redis.executePipelined(RedisCallback<Any?> { connection ->
                val strings = connection.stringCommands()
                limits.forEach { tenant ->
                    tenant.entries().forEach { (key, value) ->
                        strings.set(key.toByteArray(), value.toByteArray(), expiration, RedisStringCommands.SetOption.UPSERT)
                    }
                }
                null
            })
            true
        } catch (e: DataAccessException) {
            log.warn("Quota limits of {} tenant(s) not published: {}", limits.size, e.message)
            false
        }
    }

    private data class TenantLimits(val tenantId: String, val documents: Int, val queriesPerDay: Int) {
        fun entries() = listOf(
            documentsKey(tenantId) to documents.toString(),
            queriesPerDayKey(tenantId) to queriesPerDay.toString(),
        )
    }

    companion object {
        fun documentsKey(tenantId: String) = "quota:$tenantId:limit:documents"
        fun queriesPerDayKey(tenantId: String) = "quota:$tenantId:limit:queries_per_day"
    }
}
