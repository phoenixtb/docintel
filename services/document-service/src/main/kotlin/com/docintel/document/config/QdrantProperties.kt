package com.docintel.document.config

import io.netty.resolver.DefaultAddressResolverGroup
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ReactorClientHttpRequestFactory
import org.springframework.validation.annotation.Validated
import org.springframework.web.client.RestTemplate
import reactor.netty.http.client.HttpClient
import java.time.Duration

/**
 * Connection settings for Qdrant (QDRANT_URL, QDRANT_API_KEY).
 * Validated at startup: a missing key fails the boot, not the first reconciliation sweep.
 */
@Validated
@ConfigurationProperties(prefix = "qdrant")
data class QdrantProperties(
    @field:Pattern(regexp = "https?://.+", message = "must be an http(s) URL")
    val url: String,
    /** Sent as the `api-key` header; Qdrant answers 401 to every data call without it. */
    @field:NotBlank
    val apiKey: String,
) {
    /**
     * A client for Qdrant's REST API that sends the key on every request and opens a connection
     * for each: Qdrant closes an idle one after about 5 s, and a request sent on it at that
     * moment is lost. The JDK's client keeps one for the same 5 s and does not repeat a POST or
     * DELETE. Names are resolved by the JVM; Netty's own resolver would keep the address of a
     * recreated container for as long as Docker's DNS allows (600 s).
     */
    fun restTemplate(): RestTemplate =
        RestTemplate(
            ReactorClientHttpRequestFactory(
                HttpClient.newConnection().resolver(DefaultAddressResolverGroup.INSTANCE),
            ).apply {
                setConnectTimeout(Duration.ofSeconds(5))
                setReadTimeout(Duration.ofSeconds(10))
            },
        ).apply {
            interceptors.add(ClientHttpRequestInterceptor { request, body, execution ->
                request.headers.set(API_KEY_HEADER, apiKey)
                execution.execute(request, body)
            })
        }

    override fun toString(): String = "QdrantProperties(url=$url)"

    companion object {
        const val API_KEY_HEADER = "api-key"
    }
}

@Configuration
@EnableConfigurationProperties(QdrantProperties::class)
class QdrantConfig
