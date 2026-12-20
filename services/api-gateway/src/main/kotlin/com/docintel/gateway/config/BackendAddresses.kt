package com.docintel.gateway.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.cloud.gateway.config.HttpClientCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import reactor.netty.http.client.HttpClient
import reactor.netty.resources.ConnectionProvider
import java.time.Duration

/**
 * How long the gateway may go on using the address a host name once resolved to.
 *
 * Reactor Netty keeps a resolved address for as long as the DNS record allows, and Docker's
 * DNS allows 600 s. A backend, the policy engine or the IdP whose container is recreated can
 * come back with another address; until the cached one expired every request to it failed,
 * and only a gateway restart helped. Every outbound client of the gateway is made by [client]
 * (the route client, which Spring Cloud Gateway makes, by [bounded]), so none looks a name up
 * less often than every [ttl]. `BackendAddressesTest` fails when another class makes its own.
 *
 * The price: Netty does not go on using an expired address while DNS is unreachable. A new
 * connection made more than [ttl] after the last lookup needs DNS to answer; connections
 * already open are not affected. A failed lookup is not cached (Netty's default, stated here
 * so that it stays so): a backend that is starting is found as soon as its name resolves.
 */
@Configuration(proxyBeanMethods = false)
class BackendAddresses(
    @Value("\${docintel.gateway.backend-dns-ttl:5s}") val ttl: Duration,
    /** The route client's bound, set for the gateway's own calls too. */
    @Value("\${spring.cloud.gateway.httpclient.pool.max-idle-time:30s}")
    val maxIdle: Duration = Duration.ofSeconds(30),
) {
    // An idle connection is given up before the other side closes it (the IdP's proxy after
    // 65 s): a request sent on one that is being closed is lost.
    private val connections = ConnectionProvider.builder("gateway-calls")
        .maxConnections(500) // per host, as in HttpClient.create(); a provider's own default is 16
        .maxIdleTime(maxIdle)
        .build()

    init {
        // Netty counts the bound in whole seconds; less than one would switch the cache off.
        require(ttl >= Duration.ofSeconds(1)) { "docintel.gateway.backend-dns-ttl must be at least 1s, got $ttl" }
    }

    /** A new client for an outbound call of the gateway's own. The caller adds its timeouts. */
    fun client(): HttpClient = bounded(HttpClient.create(connections))

    fun bounded(client: HttpClient): HttpClient =
        client.resolver { spec -> spec.cacheMaxTimeToLive(ttl).cacheNegativeTimeToLive(Duration.ZERO) }

    /** The client behind every route. */
    @Bean
    fun backendAddressCustomizer(): HttpClientCustomizer = HttpClientCustomizer { bounded(it) }
}
