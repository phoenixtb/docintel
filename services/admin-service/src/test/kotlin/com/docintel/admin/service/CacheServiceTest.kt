package com.docintel.admin.service

import com.docintel.admin.config.QdrantProperties
import com.docintel.admin.domain.CacheStatsScope
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.notContaining
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** CacheService against a stub of Qdrant's HTTP API. */
class CacheServiceTest {

    private val qdrant = WireMockServer(WireMockConfiguration.options().dynamicPort()).apply { start() }
    private val service = CacheService(QdrantProperties("http://localhost:${qdrant.port()}", "test-key"), ObjectMapper())

    private val countPath = "/collections/response_cache/points/count"

    @AfterEach
    fun stop() = qdrant.stop()

    @BeforeEach
    fun stubCounts() {
        // Whole collection: 8 points, 3 of tenant-a and 5 of tenant-b.
        qdrant.stubFor(
            post(urlPathEqualTo(countPath))
                .withRequestBody(equalToJson("""{"exact": true}"""))
                .willReturn(okJson(countResponse(8)))
        )
        qdrant.stubFor(
            post(urlPathEqualTo(countPath))
                .withRequestBody(matchingJsonPath("$.filter.must[0].key", equalTo("tenant_id")))
                .withRequestBody(matchingJsonPath("$.filter.must[0].match.value", equalTo("tenant-a")))
                .willReturn(okJson(countResponse(3)))
        )
        qdrant.stubFor(
            post(urlPathEqualTo(countPath))
                .withRequestBody(matchingJsonPath("$.filter.must[0].key", equalTo("tenant_id")))
                .withRequestBody(matchingJsonPath("$.filter.must[0].match.value", equalTo("tenant-b")))
                .willReturn(okJson(countResponse(5)))
        )
    }

    @Test
    fun `counts each tenant's own entries`() {
        assertEquals(3, service.getCacheStats(CacheStatsScope.OneTenant("tenant-a")).totalEntries)
        assertEquals(5, service.getCacheStats(CacheStatsScope.OneTenant("tenant-b")).totalEntries)
    }

    @Test
    fun `counts the whole collection for all tenants`() {
        assertEquals(8, service.getCacheStats(CacheStatsScope.AllTenants).totalEntries)
    }

    @Test
    fun `asks Qdrant for an exact count`() {
        service.getCacheStats(CacheStatsScope.OneTenant("tenant-a"))

        qdrant.verify(postRequestedFor(urlPathEqualTo(countPath)).withRequestBody(matchingJsonPath("$.exact", equalTo("true"))))
    }

    @Test
    fun `sends the Qdrant api key with the count`() {
        service.getCacheStats(CacheStatsScope.AllTenants)

        qdrant.verify(postRequestedFor(urlPathEqualTo(countPath)).withHeader("api-key", equalTo("test-key")))
    }

    @Test
    fun `a tenant id with JSON metacharacters stays one string value in the count filter`() {
        val hostile = """x"}}],"should":[{"key":"tenant_id","match":{"value":"tenant-b"""

        service.getCacheStats(CacheStatsScope.OneTenant(hostile))

        qdrant.verify(
            postRequestedFor(urlPathEqualTo(countPath))
                .withRequestBody(matchingJsonPath("$.filter.must[0].match.value", equalTo(hostile)))
                .withRequestBody(notContaining("\"should\":[{"))
        )
    }

    @Test
    fun `a missing collection holds no entries`() {
        qdrant.stubFor(
            post(urlPathEqualTo(countPath))
                .withRequestBody(matchingJsonPath("$.filter.must[0].match.value", equalTo("tenant-c")))
                .willReturn(aResponse().withStatus(404).withBody("""{"status": {"error": "Not found"}}"""))
        )

        assertEquals(0, service.getCacheStats(CacheStatsScope.OneTenant("tenant-c")).totalEntries)
    }

    @Test
    fun `the stats do not report a hit rate`() {
        val fields = ObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            service.getCacheStats(CacheStatsScope.AllTenants)
        ).fieldNames().asSequence().toSet()

        assertTrue("hitRate" !in fields, "fields: $fields")
    }

    @Test
    fun `clearing a tenant's cache deletes by a filter whose tenant id is one string value`() {
        val deletePath = "/collections/response_cache/points/delete"
        qdrant.stubFor(post(urlPathEqualTo(deletePath)).willReturn(okJson("""{"result": {"status": "acknowledged"}, "status": "ok"}""")))
        val hostile = """a"}},{"key":"x"""

        val response = service.clearTenantCache(hostile)

        assertTrue(response.success)
        qdrant.verify(
            postRequestedFor(urlPathEqualTo(deletePath))
                .withRequestBody(matchingJsonPath("$.filter.must.length()", equalTo("1")))
                .withRequestBody(matchingJsonPath("$.filter.must[0].key", equalTo("tenant_id")))
                .withRequestBody(matchingJsonPath("$.filter.must[0].match.value", equalTo(hostile)))
        )
    }

    @Test
    fun `clearing the whole cache deletes its points and leaves the collection to rag-service`() {
        val deletePath = "/collections/response_cache/points/delete"
        qdrant.stubFor(post(urlPathEqualTo(deletePath)).willReturn(okJson("""{"result": {"status": "completed"}, "status": "ok"}""")))

        val response = service.clearAllCache()

        assertTrue(response.success)
        assertEquals(8, response.entriesCleared)
        // An empty filter matches every point (checked against Qdrant v1.16.3).
        qdrant.verify(postRequestedFor(urlPathEqualTo(deletePath)).withRequestBody(equalToJson("""{"filter": {}}""")))
        qdrant.verify(0, anyRequestedFor(urlPathEqualTo("/collections/response_cache")))
    }

    private fun countResponse(count: Int) = """{"result": {"count": $count}, "status": "ok", "time": 0.001}"""
}
