package com.docintel.admin.controller

import com.docintel.admin.BaseIntegrationTest
import com.docintel.admin.config.QuotaProperties
import com.docintel.admin.service.QuotaLimitPublisher
import com.docintel.admin.support.asGatewayUser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.net.ServerSocket
import java.time.Duration

/**
 * Tenants' quota limits reach the shared Redis, where the gateway and document-service read
 * them (docs/contracts/quotas.md): on a change, and on every sweep for all active tenants.
 */
@AutoConfigureMockMvc
class TenantQuotaLimitsTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var jdbcTemplate: JdbcTemplate
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var publisher: QuotaLimitPublisher

    @BeforeEach
    fun setUp() {
        jdbcTemplate.execute("DELETE FROM admin.model_profiles")
        jdbcTemplate.execute("DELETE FROM admin.tenants")
        redis.connectionFactory!!.connection.use { it.serverCommands().flushAll() }
    }

    private fun tenant(id: String, status: String = "ACTIVE", documents: Int = 1000, queries: Int = 10000) {
        jdbcTemplate.update(
            "INSERT INTO admin.tenants (id, name, status, quota_documents, quota_queries_per_day) VALUES (?, ?, ?, ?, ?)",
            id, id, status, documents, queries,
        )
    }

    private fun put(tenantId: String, body: String) = mockMvc.perform(
        MockMvcRequestBuilders.put("/internal/tenants/$tenantId")
            .asGatewayUser("platform", "platform_admin")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body)
    )

    @Test
    fun `a changed quota is in Redis when the change returns, with both limits and their TTL`() {
        tenant("acme")

        put("acme", """{"quotaQueriesPerDay": 5}""").andExpect(status().isOk)

        assertEquals("5", redis.opsForValue().get(QuotaLimitPublisher.queriesPerDayKey("acme")))
        assertEquals("1000", redis.opsForValue().get(QuotaLimitPublisher.documentsKey("acme")))
        val ttl = redis.getExpire(QuotaLimitPublisher.queriesPerDayKey("acme"))
        assertTrue(ttl in 1..Duration.ofMinutes(15).seconds, "TTL $ttl s")
    }

    @Test
    fun `a sweep writes every active tenant and none being deleted`() {
        tenant("acme", documents = 3, queries = 40)
        tenant("globex", documents = 7, queries = 80)
        tenant("leaving", status = "DELETING")

        assertEquals(2, publisher.publishAll())

        assertEquals("3", redis.opsForValue().get(QuotaLimitPublisher.documentsKey("acme")))
        assertEquals("80", redis.opsForValue().get(QuotaLimitPublisher.queriesPerDayKey("globex")))
        assertNull(redis.opsForValue().get(QuotaLimitPublisher.documentsKey("leaving")))
        assertNull(redis.opsForValue().get(QuotaLimitPublisher.queriesPerDayKey("leaving")))
    }

    @Test
    fun `a negative quota is refused and nothing is published`() {
        tenant("acme")

        put("acme", """{"quotaDocuments": -1}""").andExpect(status().isBadRequest)

        assertNull(redis.opsForValue().get(QuotaLimitPublisher.documentsKey("acme")))
        assertEquals(1000, jdbcTemplate.queryForObject("SELECT quota_documents FROM admin.tenants WHERE id = 'acme'", Int::class.java))
    }

    @Test
    fun `a Redis that refuses leaves the limits to the next sweep and fails nothing`() {
        tenant("acme")
        val closedPort = ServerSocket(0).use { it.localPort }
        val factory = LettuceConnectionFactory(
            RedisStandaloneConfiguration("localhost", closedPort),
            LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(500)).build(),
        ).apply { afterPropertiesSet(); start() }
        try {
            val unreachable = QuotaLimitPublisher(jdbcTemplate, StringRedisTemplate(factory), QuotaProperties())

            assertFalse(unreachable.publish("acme"))
            assertEquals(0, unreachable.publishAll())
        } finally {
            factory.destroy()
        }
    }

    @Test
    fun `a limit TTL shorter than two publish intervals is refused at startup`() {
        assertThrows(IllegalArgumentException::class.java) {
            QuotaProperties(publishInterval = Duration.ofMinutes(5), limitTtl = Duration.ofMinutes(9))
        }
    }
}
