package com.docintel.document.service

import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.repository.DocumentRepository
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** How the document quota reads its limit and decides; the database side is DocumentQuotaUploadTest's. */
class DocumentQuotaTest {

    private val values = mockk<ValueOperations<String, String>>()
    private val redis = mockk<StringRedisTemplate> { every { opsForValue() } returns values }
    private val documents = mockk<DocumentRepository>()
    private val meters = SimpleMeterRegistry()
    private val quota = DocumentQuota(redis, documents, meters)

    private fun outcome(name: String) =
        meters.find(DocumentQuota.CHECKS_METRIC).tags("kind", "documents", "outcome", name).counter()?.count() ?: 0.0

    private fun holding(count: Long) {
        every { documents.countByTenantIdAndStatusNot("acme", ProcessingStatus.DELETING) } returns count
        every { documents.lockTenantDocumentQuota("document-quota:acme") } returns 1
    }

    @Test
    fun `the published limit is read from the tenant's key`() {
        every { values.get("quota:acme:limit:documents") } returns "25"

        assertEquals(25, quota.limitOf("acme"))
    }

    @Test
    fun `no published limit is no limit`() {
        every { values.get(any()) } returns null

        assertNull(quota.limitOf("acme"))
        assertEquals(1.0, outcome("no_limit"))
    }

    @Test
    fun `a limit that is not a number is no limit`() {
        every { values.get(any()) } returns "plenty"

        assertNull(quota.limitOf("acme"))
        assertEquals(1.0, outcome("no_limit"))
    }

    @Test
    fun `a Redis that fails is no limit, counted as unchecked`() {
        every { values.get(any()) } throws RedisConnectionFailureException("down")

        assertNull(quota.limitOf("acme"))
        assertEquals(1.0, outcome("unchecked"))
    }

    @Test
    fun `under the lock an upload below the limit is counted`() {
        holding(2)

        quota.lock("acme")
        quota.refuseIfFull("acme", 3, underLock = true)

        verify { documents.lockTenantDocumentQuota("document-quota:acme") }
        assertEquals(1.0, outcome("counted"))
    }

    @Test
    fun `an upload at the limit is refused, with the limit`() {
        holding(3)

        val refusal = assertFailsWith<DocumentQuotaExceededException> { quota.refuseIfFull("acme", 3, underLock = false) }

        assertEquals(3, refusal.limit)
        assertEquals(1.0, outcome("refused"))
    }

    @Test
    fun `the look before storing takes no lock and counts nothing`() {
        holding(0)

        quota.refuseIfFull("acme", 3, underLock = false)

        verify(exactly = 0) { documents.lockTenantDocumentQuota(any()) }
        assertEquals(0.0, outcome("counted"))
    }
}
