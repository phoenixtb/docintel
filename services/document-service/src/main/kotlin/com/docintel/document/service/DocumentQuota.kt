package com.docintel.document.service

import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.DocumentRepository
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component

/** An upload would take the tenant past its document quota. */
class DocumentQuotaExceededException(val limit: Long) : RuntimeException("Document quota of $limit reached")

/**
 * A tenant's document quota (docs/contracts/quotas.md, docs/adr/0017-quotas.md).
 *
 * The limit is what admin-service published to the shared Redis, `quota:{tenant}:limit:documents`.
 * A missing or non-numeric value, or a Redis that fails, is no limit: a quota limits use, it is
 * not an access rule. A tenant's documents are its rows not being deleted, counted here, the
 * only service that knows them.
 */
@Component
class DocumentQuota(
    private val redis: StringRedisTemplate,
    private val documents: DocumentRepository,
    private val meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** The tenant's limit; null when none applies. Read before any transaction: it is a remote call. */
    fun limitOf(tenantId: String): Long? {
        val value = try {
            redis.opsForValue().get(limitKey(tenantId))
        } catch (e: DataAccessException) {
            log.warn("Document quota not checked for tenant {}: Redis gave no answer ({})", tenantId, e.javaClass.simpleName)
            record(UNCHECKED)
            return null
        }
        val limit = value?.trim()?.toLongOrNull()
        if (limit == null) record(NO_LIMIT)
        return limit
    }

    /**
     * Refuses an upload that would add a document beyond [limit]. Without [lock] it is the cheap
     * look before the file is stored; with it, the decision: inside the registering transaction,
     * after taking the tenant's quota lock, so that concurrent uploads count one after another.
     */
    fun refuseIfFull(tenantId: String, limit: Long, lock: Boolean) {
        if (lock) documents.lockTenantDocumentQuota(LOCK_PREFIX + tenantId)
        val held = documents.countByTenantIdAndStatusNot(tenantId, ProcessingStatus.DELETING)
        if (held >= limit) {
            record(REFUSED)
            log.info("Document quota of tenant {} used up ({} of {})", tenantId, held, limit)
            throw DocumentQuotaExceededException(limit)
        }
        if (lock) record(COUNTED)
    }

    private fun record(outcome: String) =
        meters.counter(CHECKS_METRIC, "kind", "documents", "outcome", outcome).increment()

    companion object {
        /** The same metric as the gateway's query quota, `kind=documents`. */
        const val CHECKS_METRIC = "docintel.quota.checks"
        private const val COUNTED = "counted"
        private const val REFUSED = "refused"
        private const val NO_LIMIT = "no_limit"
        private const val UNCHECKED = "unchecked"
        private const val LOCK_PREFIX = "document-quota:"

        fun limitKey(tenantId: String) = "quota:$tenantId:limit:documents"
    }
}
