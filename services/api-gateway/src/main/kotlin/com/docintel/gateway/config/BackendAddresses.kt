package com.docintel.gateway.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.cloud.gateway.config.HttpClientCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import reactor.netty.http.client.HttpClient
import java.time.Duration

/**
 * How long the gateway may go on using the address a host name once resolved to.
 *
 * Reactor Netty keeps a resolved address for as long as the DNS record allows, and Docker's
 * DNS allows 600 s. A backend, the policy engine or the IdP whose container is recreated can
 * come back with another address; until the cached one expired every request to it failed,
 * and only a gateway restart helped. Every outbound client of the gateway is built through
 * [bounded], so none keeps an address longer than [ttl].
 *
 * A failed lookup is not cached at all: a backend that is starting is found as soon as its
 * name resolves.
 */
@Configuration(proxyBeanMethods = false)
class BackendAddresses(
    @Value("\${docintel.gateway.backend-dns-ttl:5s}") val ttl: Duration,
) {
    init {
        require(!ttl.isNegative && !ttl.isZero) { "docintel.gateway.backend-dns-ttl must be positive, got $ttl" }
    }

    fun bounded(client: HttpClient): HttpClient =
        client.resolver { spec -> spec.cacheMaxTimeToLive(ttl).cacheNegativeTimeToLive(Duration.ZERO) }

    /** The client behind every route. */
    @Bean
    fun backendAddressCustomizer(): HttpClientCustomizer = HttpClientCustomizer { bounded(it) }
}
