package com.docintel.admin.service

import com.docintel.admin.config.QdrantProperties
import com.docintel.admin.domain.CacheStatsScope
import com.docintel.admin.dto.CacheStats
import com.docintel.admin.dto.ClearCacheResponse
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException

/**
 * The response cache rag-service keeps in Qdrant: one collection shared by every tenant, each
 * point carrying its tenant in the `tenant_id` payload field (rag-service src/components/cache.py).
 *
 * Request bodies are built as maps and serialised by Jackson, so a tenant id is always a JSON
 * string value whatever characters it holds.
 */
@Service
class CacheService(
    qdrant: QdrantProperties,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val qdrantUrl = qdrant.url
    private val restTemplate = qdrant.restTemplate()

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
            // The points, not the collection: it is rag-service's, which creates it with its
            // own vector size and indexes and would not notice it being replaced.
            if (count > 0) {
                restTemplate.postForObject(
                    "$qdrantUrl/collections/$CACHE_COLLECTION/points/delete?wait=true",
                    jsonEntity(mapOf("filter" to emptyMap<String, Any>())),
                    Map::class.java,
                )
            }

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
     * Removes the tenant's cached answers, for the tenant's deletion: unlike
     * [clearTenantCache] a failure is thrown, so the step is retried. A cache collection that
     * does not exist yet holds nothing of the tenant and counts as done.
     */
    fun removeTenantEntries(tenantId: String) {
        try {
            restTemplate.postForObject(
                "$qdrantUrl/collections/$CACHE_COLLECTION/points/delete?wait=true",
                jsonEntity(mapOf("filter" to tenantFilter(tenantId))),
                Map::class.java,
            )
        } catch (e: HttpClientErrorException.NotFound) {
            log.debug("No response cache collection; nothing of tenant={} to remove", tenantId)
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
