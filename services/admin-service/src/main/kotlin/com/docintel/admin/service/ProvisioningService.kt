package com.docintel.admin.service

import com.docintel.admin.config.ObjectStoreProperties
import com.docintel.admin.config.QdrantProperties
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException
import software.amazon.awssdk.services.s3.model.NoSuchBucketException
import software.amazon.awssdk.services.s3.model.ObjectIdentifier

/**
 * Per-tenant Qdrant collections and object-store buckets: the bucket is created with the
 * tenant (TenantManagementService), both are removed by the tenant's deletion
 * (TenantDeletionSteps).
 */
@Service
class ProvisioningService(
    private val s3: S3Client,
    private val objectStore: ObjectStoreProperties,
    qdrant: QdrantProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val qdrantUrl = qdrant.url
    private val restTemplate = qdrant.restTemplate()

    // -------------------------------------------------------------------------
    // Qdrant
    // -------------------------------------------------------------------------

    // A tenant's collection is created by ingestion-service on the tenant's first ingestion,
    // with the schema readers and writers agree on (docs/contracts/vector-store.md). This
    // service only removes it with the tenant.

    /**
     * Removes the tenant's collection. Qdrant answers 200 for a collection that does not
     * exist; a 404 is treated the same. Any other failure is thrown.
     */
    fun deleteQdrantCollection(tenantId: String) {
        val collectionName = "documents_$tenantId"
        try {
            restTemplate.delete("$qdrantUrl/collections/$collectionName")
            log.info("Deleted Qdrant collection: {}", collectionName)
        } catch (e: HttpClientErrorException.NotFound) {
            log.debug("Qdrant collection {} already absent", collectionName)
        }
    }

    // -------------------------------------------------------------------------
    // Object store (S3-compatible)
    // -------------------------------------------------------------------------

    /**
     * Best-effort: document-service creates the bucket on first upload anyway, so a failure
     * here must not fail tenant creation.
     */
    fun createTenantBucket(tenantId: String) {
        val bucket = tenantBucket(tenantId)
        try {
            s3.createBucket { req ->
                req.bucket(bucket)
                if (objectStore.region != "us-east-1") {
                    req.createBucketConfiguration { it.locationConstraint(objectStore.region) }
                }
            }
            log.info("Created bucket {}", bucket)
        } catch (e: BucketAlreadyOwnedByYouException) {
            log.debug("Bucket {} already exists", bucket)
        } catch (e: SdkException) {
            log.warn("Could not create bucket {}: {}", bucket, e.message)
        }
    }

    /**
     * Removes every object of the tenant's bucket, then the bucket, and returns how many
     * objects it removed. A bucket that does not exist is done. Each page is listed from the
     * start, since the page before it is gone; a call that stops half-way is repeated and
     * carries on with what is left. Any failure is thrown, including an object the store
     * refuses to delete or keeps listing after deleting it.
     */
    fun purgeTenantBucket(tenantId: String): Int {
        val bucket = tenantBucket(tenantId)
        var removed = 0
        var previous = emptySet<String>()
        try {
            while (true) {
                val keys = s3.listObjectsV2 { it.bucket(bucket).maxKeys(LIST_PAGE_SIZE) }.contents().map { it.key() }
                if (keys.isEmpty()) break
                // A store that reports a delete as done and still lists the object would keep
                // this loop, and the scheduler's only thread, busy for ever.
                check(keys.none { it in previous }) { "bucket $bucket still lists objects it reported deleted" }
                previous = keys.toSet()
                val result = s3.deleteObjects { request ->
                    request.bucket(bucket).delete { delete ->
                        delete.quiet(true).objects(keys.map { key -> ObjectIdentifier.builder().key(key).build() })
                    }
                }
                if (result.hasErrors() && result.errors().isNotEmpty()) {
                    val first = result.errors().first()
                    throw IllegalStateException(
                        "${result.errors().size} object(s) of bucket $bucket were not deleted, first: ${first.code()}",
                    )
                }
                removed += keys.size
            }
            s3.deleteBucket { it.bucket(bucket) }
            log.info("Removed bucket {} and its {} object(s)", bucket, removed)
        } catch (e: NoSuchBucketException) {
            log.debug("Bucket {} already absent", bucket)
        }
        return removed
    }

    private fun tenantBucket(tenantId: String) = "docintel-$tenantId"

    private companion object {
        /** The most keys one DeleteObjects call takes. */
        const val LIST_PAGE_SIZE = 1000
    }
}
