package com.docintel.admin.service

import com.docintel.admin.config.ObjectStoreProperties
import com.docintel.admin.config.QdrantProperties
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException
import software.amazon.awssdk.services.s3.model.NoSuchBucketException
import software.amazon.awssdk.services.s3.model.S3Exception

/**
 * Provisions and deprovisions per-tenant Qdrant collections and object-store buckets.
 * Called by TenantManagementService on tenant create/delete.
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

    fun deleteQdrantCollection(tenantId: String) {
        val collectionName = "documents_$tenantId"
        try {
            restTemplate.delete("$qdrantUrl/collections/$collectionName")
            log.info("Deleted Qdrant collection: {}", collectionName)
        } catch (e: Exception) {
            log.warn("Could not delete Qdrant collection {}: {}", collectionName, e.message)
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
     * Remove the tenant bucket. S3 refuses to delete a non-empty bucket; that case is logged
     * and left for an operator (documents are deleted asynchronously by document-service).
     */
    fun deleteTenantBucket(tenantId: String) {
        val bucket = tenantBucket(tenantId)
        try {
            s3.deleteBucket { it.bucket(bucket) }
            log.info("Deleted bucket {}", bucket)
        } catch (e: NoSuchBucketException) {
            log.debug("Bucket {} already absent", bucket)
        } catch (e: S3Exception) {
            if (e.awsErrorDetails()?.errorCode() == "BucketNotEmpty") {
                log.warn("Bucket {} not deleted: it still contains objects", bucket)
            } else {
                log.warn("Could not delete bucket {}: {}", bucket, e.message)
            }
        } catch (e: SdkException) {
            log.warn("Could not delete bucket {}: {}", bucket, e.message)
        }
    }

    private fun tenantBucket(tenantId: String) = "docintel-$tenantId"
}
