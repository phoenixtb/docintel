package com.docintel.gateway.config

import com.docintel.gateway.support.GatewayTestInfra
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.cloud.gateway.config.HttpClientProperties
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import reactor.netty.http.client.HttpClient
import java.time.Duration
import kotlin.test.assertEquals

/**
 * No outbound client of the gateway keeps a resolved address longer than the configured bound.
 * That a moved backend is in fact reached again is shown against a running stack
 * (tests/integration/run_failure_suite.py, case moved-backend).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class BackendAddressesTest {

    /** The client Spring Cloud Gateway forwards every route with. */
    @Autowired
    private lateinit var routeClient: HttpClient

    @Autowired
    private lateinit var addresses: BackendAddresses

    @Autowired
    private lateinit var routeProperties: HttpClientProperties

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun configureProperties(registry: DynamicPropertyRegistry) {
            GatewayTestInfra.registerProperties(registry)
            registry.add("docintel.gateway.backend-dns-ttl") { "7s" }
        }
    }

    @Test
    fun `the client behind the routes keeps an address for the configured time and no failed lookup`() {
        val resolver = routeClient.configuration().nameResolverProvider!!

        assertEquals(Duration.ofSeconds(7), resolver.cacheMaxTimeToLive())
        assertEquals(Duration.ZERO, resolver.cacheNegativeTimeToLive())
    }

    @Test
    fun `a client built for the policy engine or the IdP gets the same bound`() {
        val resolver = addresses.bounded(HttpClient.create()).configuration().nameResolverProvider!!

        assertEquals(Duration.ofSeconds(7), resolver.cacheMaxTimeToLive())
        assertEquals(Duration.ZERO, resolver.cacheNegativeTimeToLive())
    }

    @Test
    fun `an idle pooled connection is closed after the configured time`() {
        assertEquals(Duration.ofSeconds(30), routeProperties.pool.maxIdleTime)
    }

    @Test
    fun `a bound of zero is refused at start`() {
        assertThrows<IllegalArgumentException> { BackendAddresses(Duration.ZERO) }
    }
}
