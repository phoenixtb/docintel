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
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate

@Service
class RagServiceClient(
    @Value("\${rag-service.url:http://rag-service:8000}") private val ragServiceUrl: String,
    private val serviceTokenSigner: ServiceTokenSigner,
    // The registry makes each call an observation: with tracing on it is a client span and the
    // call carries `traceparent`, so the callee's spans join this trace. Tests pass none.
    observations: ObservationRegistry = ObservationRegistry.NOOP,
) {
    private val log = LoggerFactory.getLogger(RagServiceClient::class.java)
    private val rest = RestTemplate(SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(5_000)
        setReadTimeout(30_000)
    }).apply { observationRegistry = observations }

    /** Headers of one call: a service token signed for this request, this tenant and rag-service. */
    private fun headers(tenantId: String): HttpHeaders = HttpHeaders().apply {
        set("X-Internal-Service-Token", serviceTokenSigner.sign(RAG_SERVICE, tenantId))
        MDC.get("requestId")?.let { set("X-Request-Id", it) }
    }

    private companion object {
        /** The audience of the tokens this client signs. */
        const val RAG_SERVICE = "rag-service"
    }

    fun deleteAllConversations(tenantId: String) {
        try {
            rest.exchange(
                "$ragServiceUrl/internal/conversations/tenant",
                HttpMethod.DELETE,
                HttpEntity<Void>(headers(tenantId)),
                Void::class.java,
            )
            log.info("Deleted all conversations for tenant {}", tenantId)
        } catch (e: HttpClientErrorException.NotFound) {
            log.debug("No conversations found for tenant {} (404 is OK)", tenantId)
        } catch (e: Exception) {
            log.error("Failed to delete conversations for tenant {}: {}", tenantId, e.message)
            throw e
        }
    }
}
