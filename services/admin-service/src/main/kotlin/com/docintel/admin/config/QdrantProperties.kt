package com.docintel.admin.config

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.validation.annotation.Validated
import org.springframework.web.client.RestTemplate

/**
 * Connection settings for Qdrant (QDRANT_URL, QDRANT_API_KEY).
 * Validated at startup: a missing key fails the boot, not the first tenant created.
 */
@Validated
@ConfigurationProperties(prefix = "qdrant")
data class QdrantProperties(
    @field:Pattern(regexp = "https?://.+", message = "must be an http(s) URL")
    val url: String,
    /** Sent as the `api-key` header; Qdrant answers 401 to every data call without it. */
    @field:NotBlank
    val apiKey: String,
    /** Vector size of a tenant collection created at provisioning. */
    val embeddingDim: Int = 768,
) {
    /** A client for Qdrant's REST API that sends the key on every request. */
    fun restTemplate(): RestTemplate =
        RestTemplate(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(5000)
            setReadTimeout(10000)
        }).apply {
            interceptors.add(ClientHttpRequestInterceptor { request, body, execution ->
                request.headers.set(API_KEY_HEADER, apiKey)
                execution.execute(request, body)
            })
        }

    override fun toString(): String = "QdrantProperties(url=$url, embeddingDim=$embeddingDim)"

    companion object {
        const val API_KEY_HEADER = "api-key"
    }
}

@Configuration
@EnableConfigurationProperties(QdrantProperties::class)
class QdrantConfig
