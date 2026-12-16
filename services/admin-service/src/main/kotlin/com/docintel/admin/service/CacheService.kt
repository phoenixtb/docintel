package com.docintel.admin.service

import com.docintel.admin.domain.CacheStatsScope
import com.docintel.admin.dto.CacheStats
import com.docintel.admin.dto.ClearCacheResponse
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate

/**
 * The response cache rag-service keeps in Qdrant: one collection shared by every tenant, each
 * point carrying its tenant in the `tenant_id` payload field (rag-service src/components/cache.py).
 *
 * Request bodies are built as maps and serialised by Jackson, so a tenant id is always a JSON
 * string value whatever characters it holds.
 */
@Service
class CacheService(
    @Value("\${qdrant.url:http://localhost:6333}")
    private val qdrantUrl: String,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val restTemplate = RestTemplate(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(5000)
        setReadTimeout(10000)
    })

    /**
     * The number of cached responses in [scope]: the whole collection, or the points of one
     * tenant. A collection that does not exist yet holds no entries. Hit rate is not reported
     * here: it is measured per tenant by analytics-service (`TenantUsage.cacheHitRate`).
     */
    fun getCacheStats(scope: CacheStatsScope): CacheStats =
        CacheStats(
            totalEntries = countPoints(scope),
            avgLatencySavedMs = 0,
            oldestEntry = null,
            newestEntry = null,
        )

    fun clearAllCache(): ClearCacheResponse {
        return try {
            val count = countPoints(CacheStatsScope.AllTenants)

            try {
                restTemplate.delete("$qdrantUrl/collections/$CACHE_COLLECTION")
            } catch (e: Exception) {
                // Collection might not exist
            }

            restTemplate.put(
                "$qdrantUrl/collections/$CACHE_COLLECTION",
                jsonEntity(mapOf("vectors" to mapOf("size" to 768, "distance" to "Cosine"))),
            )
            restTemplate.put(
                "$qdrantUrl/collections/$CACHE_COLLECTION/index",
                jsonEntity(mapOf("field_name" to TENANT_FIELD, "field_schema" to "keyword")),
            )

            ClearCacheResponse(success = true, entriesCleared = count, tenantId = null)
        } catch (e: Exception) {
            log.warn("Clearing the response cache failed: {}", e.message)
            ClearCacheResponse(success = false, entriesCleared = 0, tenantId = null)
        }
    }

    fun clearTenantCache(tenantId: String): ClearCacheResponse {
        return try {
            restTemplate.postForObject(
                "$qdrantUrl/collections/$CACHE_COLLECTION/points/delete",
                jsonEntity(mapOf("filter" to tenantFilter(tenantId))),
                Map::class.java,
            )
            ClearCacheResponse(
                success = true,
                entriesCleared = 0, // Can't easily get count before delete
                tenantId = tenantId,
            )
        } catch (e: Exception) {
            log.warn("Clearing the response cache of tenant={} failed: {}", tenantId, e.message)
            ClearCacheResponse(success = false, entriesCleared = 0, tenantId = tenantId)
        }
    }

    /**
     * Exact point count (Qdrant `POST /points/count`). A missing collection counts 0; any other
     * failure is logged and also counts 0, so a Qdrant outage does not fail the admin pages.
     */
    private fun countPoints(scope: CacheStatsScope): Long {
        val body = when (scope) {
            CacheStatsScope.AllTenants -> mapOf("exact" to true)
            is CacheStatsScope.OneTenant -> mapOf("exact" to true, "filter" to tenantFilter(scope.tenantId))
        }
        return try {
            val response = restTemplate.postForObject(
                "$qdrantUrl/collections/$CACHE_COLLECTION/points/count",
                jsonEntity(body),
                Map::class.java,
            )
            val result = response?.get("result") as? Map<*, *>
            (result?.get("count") as? Number)?.toLong() ?: 0L
        } catch (e: HttpClientErrorException.NotFound) {
            0L
        } catch (e: Exception) {
            log.warn("Counting response-cache entries failed ({}): {}", scope, e.message)
            0L
        }
    }

    private fun tenantFilter(tenantId: String): Map<String, Any> =
        mapOf("must" to listOf(mapOf("key" to TENANT_FIELD, "match" to mapOf("value" to tenantId))))

    private fun jsonEntity(body: Map<String, Any>): HttpEntity<String> =
        HttpEntity(
            objectMapper.writeValueAsString(body),
            HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON },
        )

    private companion object {
        const val CACHE_COLLECTION = "response_cache"

        /** Payload field rag-service writes the tenant into (src/components/cache.py). */
        const val TENANT_FIELD = "tenant_id"
    }
}
