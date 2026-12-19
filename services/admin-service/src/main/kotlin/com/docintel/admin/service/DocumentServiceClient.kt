package com.docintel.admin.service

import io.micrometer.observation.ObservationRegistry
import com.docintel.identity.ServiceTokenSigner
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
    // The registry makes each call an observation: with tracing on it is a client span and the
    // call carries `traceparent`, so the callee's spans join this trace. Tests pass none.
    observations: ObservationRegistry = ObservationRegistry.NOOP,
) {
    private val log = LoggerFactory.getLogger(DocumentServiceClient::class.java)
    private val rest = RestTemplate(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(5_000)
        setReadTimeout(60_000)
    }).apply { observationRegistry = observations }

    /** Headers of one call: a service token signed for this request, this tenant and document-service. */
    private fun headers(tenantId: String): HttpHeaders = HttpHeaders().apply {
        set("X-Internal-Service-Token", serviceTokenSigner.sign(DOCUMENT_SERVICE, tenantId))
        MDC.get("requestId")?.let { set("X-Request-Id", it) }
    }

    private companion object {
        /** The audience of the tokens this client signs. */
        const val DOCUMENT_SERVICE = "document-service"
    }

    /**
     * Asks document-service to remove everything it holds for [tenantId] and returns how many
     * document rows remain. Documents are removed in the background there, so the caller
     * repeats the call until it returns 0; at 0 the tenant's data sources are gone as well.
     * Any failure, and an answer without the count, is thrown.
     */
    fun purgeTenant(tenantId: String): Long {
        val body = rest.exchange(
            "$documentServiceUrl/internal/tenant-data",
            HttpMethod.DELETE,
            HttpEntity<Void>(headers(tenantId)),
            Map::class.java,
        ).body
        return (body?.get("documents_remaining") as? Number)?.toLong()
            ?: throw IllegalStateException("document-service answered without documents_remaining")
    }
}
