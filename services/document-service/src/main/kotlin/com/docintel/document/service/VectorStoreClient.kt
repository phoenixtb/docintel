package com.docintel.document.service

import io.micrometer.observation.ObservationRegistry
import com.docintel.identity.ServiceTokenSigner
import com.fasterxml.jackson.annotation.JsonProperty
import io.netty.channel.ChannelOption
import io.netty.handler.timeout.ReadTimeoutHandler
import io.netty.handler.timeout.WriteTimeoutHandler
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.stereotype.Service
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody
import reactor.netty.http.client.HttpClient
import reactor.netty.resources.ConnectionProvider
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

data class VectorDeleteResponse(
    val deleted: Boolean,
    @JsonProperty("document_id") val documentId: String? = null,
    @JsonProperty("tenant_id") val tenantId: String? = null
)

/**
 * HTTP client for vector-store (Qdrant) operations in ingestion-service.
 *
 * Only covers deletion endpoints. Document ingestion is now triggered via the
 * [documents.ready] Redis stream rather than a direct REST call.
 */
@Service
class VectorStoreClient(
    @Value("\${ingestion-service.url:http://localhost:8001}")
    private val ingestionServiceUrl: String,
    private val serviceTokenSigner: ServiceTokenSigner,
    // The registry makes each call an observation: with tracing on it is a client span and the
    // call carries `traceparent`, so the callee's spans join this trace. Tests pass none.
    observations: ObservationRegistry = ObservationRegistry.NOOP,
) {
    // Idle connections are given up before ingestion-service closes them (75 s): a request sent
    // on one that is being closed is lost.
    private val httpClient = HttpClient.create(
        ConnectionProvider.builder("ingestion-service").maxIdleTime(Duration.ofSeconds(30)).build(),
    )
        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)
        .responseTimeout(Duration.ofSeconds(15))
        .doOnConnected { conn ->
            conn.addHandlerLast(ReadTimeoutHandler(15, TimeUnit.SECONDS))
            conn.addHandlerLast(WriteTimeoutHandler(5, TimeUnit.SECONDS))
        }

    private val webClient = WebClient.builder()
        .baseUrl(ingestionServiceUrl)
        .observationRegistry(observations)
        .clientConnector(ReactorClientHttpConnector(httpClient))
        .build()

    private fun applyInternalAuth(headers: org.springframework.http.HttpHeaders, tenantId: String) {
        // Signed per call: the token names this service, ingestion-service and the tenant.
        headers.set("X-Internal-Service-Token", serviceTokenSigner.sign(INGESTION_SERVICE, tenantId))
        MDC.get("requestId")?.let { headers.set("X-Request-Id", it) }
    }

    suspend fun deleteDocumentVectors(tenantId: String, documentId: UUID): Boolean {
        return try {
            webClient.delete()
                // A template, not a built string: the template is the `uri` label of the client timer.
                .uri("/vectors/{tenantId}/{documentId}", tenantId, documentId)
                .headers { applyInternalAuth(it, tenantId) }
                .retrieve()
                .awaitBody<VectorDeleteResponse>()
            true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun deleteTenantVectors(tenantId: String): Boolean {
        return try {
            webClient.delete()
                .uri("/vectors/{tenantId}", tenantId)
                .headers { applyInternalAuth(it, tenantId) }
                .retrieve()
                .awaitBody<VectorDeleteResponse>()
            true
        } catch (e: Exception) {
            false
        }
    }

    private companion object {
        /** The audience of the tokens this client signs. */
        const val INGESTION_SERVICE = "ingestion-service"
    }
}
