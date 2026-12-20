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
import java.nio.file.Files
import java.nio.file.Path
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
    fun `a client made for the gateway's own calls gets the same bound`() {
        val resolver = addresses.client().configuration().nameResolverProvider!!

        assertEquals(Duration.ofSeconds(7), resolver.cacheMaxTimeToLive())
    }

    @Test
    fun `no other class makes an HttpClient of its own`() {
        // OPA, the IdP's key set and its token endpoint get their clients from BackendAddresses.
        // One made with HttpClient.create() elsewhere would keep an address for as long as DNS allows.
        val sources = Path.of("src/main/kotlin")
        val makers = Files.walk(sources).use { files ->
            files.filter { it.toString().endsWith(".kt") }
                .filter { Regex("""HttpClient\s*\.\s*(create|newConnection)\s*\(""").containsMatchIn(Files.readString(it)) }
                .map { it.fileName.toString() }
                .toList()
        }

        assertEquals(listOf("BackendAddresses.kt"), makers)
    }

    @Test
    fun `an idle pooled connection is closed after the configured time`() {
        assertEquals(Duration.ofSeconds(30), routeProperties.pool.maxIdleTime)
        assertEquals(Duration.ofSeconds(30), addresses.maxIdle)
    }

    @Test
    fun `a bound under a second, which Netty would count as no cache at all, is refused at start`() {
        assertThrows<IllegalArgumentException> { BackendAddresses(Duration.ZERO) }
        assertThrows<IllegalArgumentException> { BackendAddresses(Duration.ofMillis(500)) }
    }
}
