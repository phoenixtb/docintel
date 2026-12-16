package com.docintel.admin.service

import com.docintel.admin.filter.ServiceTokenSigner
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate

/**
 * Internal HTTP client for document-service.
 *
 * Authenticates with a service token admin-service signs per call (docs/contracts/internal-auth.md).
 * Forwards X-Request-Id for end-to-end trace propagation.
 */
@Service
class DocumentServiceClient(
    @Value("\${document-service.url:http://document-service:8081}") private val documentServiceUrl: String,
    private val serviceTokenSigner: ServiceTokenSigner,
) {
    private val log = LoggerFactory.getLogger(DocumentServiceClient::class.java)
    private val rest = RestTemplate(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(5_000)
        setReadTimeout(60_000)
    })

    /** Headers of one call: a service token signed for this request, this tenant and document-service. */
    private fun headers(tenantId: String): HttpHeaders = HttpHeaders().apply {
        set("X-Internal-Service-Token", serviceTokenSigner.sign(DOCUMENT_SERVICE, tenantId))
        MDC.get("requestId")?.let { set("X-Request-Id", it) }
    }

    private companion object {
        /** The audience of the tokens this client signs. */
        const val DOCUMENT_SERVICE = "document-service"
    }

    fun deleteAllDocuments(tenantId: String) {
        try {
            rest.exchange(
                "$documentServiceUrl/internal/documents/all",
                HttpMethod.DELETE,
                HttpEntity<Void>(headers(tenantId)),
                Void::class.java,
            )
            log.info("Deleted all documents for tenant {}", tenantId)
        } catch (e: Exception) {
            log.error("Failed to delete documents for tenant {}: {}", tenantId, e.message)
            throw e
        }
    }
}
