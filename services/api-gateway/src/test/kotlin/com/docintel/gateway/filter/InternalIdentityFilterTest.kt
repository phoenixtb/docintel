package com.docintel.gateway.filter

import com.docintel.gateway.config.InternalIdentityProperties
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InternalIdentityFilterTest {

    private val key: ECKey = ECKeyGenerator(Curve.P_256).generate()
    private val now = Instant.parse("2026-12-16T10:00:00Z")
    private val properties = InternalIdentityProperties(privateKey = base64(key), ttl = Duration.ofSeconds(60))
    private val filter = InternalIdentityFilter(properties, Clock.fixed(now, ZoneOffset.UTC))
    private val chain: GatewayFilterChain = mockk()

    private fun base64(ecKey: ECKey) = Base64.getEncoder().encodeToString(ecKey.toECPrivateKey().encoded)

    private fun exchange(audience: Any? = "rag-service", configure: MockServerHttpRequest.BaseBuilder<*>.() -> Unit = {}): ServerWebExchange {
        val request = MockServerHttpRequest.get("/api/v1/query")
            .header(RequestCorrelationFilter.REQUEST_ID_HEADER, "req-1")
            .header(TenantFilter.TENANT_HEADER, "acme")
            .header(TenantFilter.USER_ID_HEADER, "user-1")
            .header(TenantFilter.USER_ROLE_HEADER, "tenant_admin")
            .header(TenantFilter.USER_ROLES_HEADER, "documents:read, query:execute,")
            .header(TenantFilter.USER_CLEARANCE_HEADER, "confidential")
            .apply(configure)
            .build()
        return MockServerWebExchange.from(request).also { exchange ->
            val route = Route.async().id("r").uri("http://backend:1").predicate { true }
            if (audience != null) route.metadata(InternalIdentityFilter.AUDIENCE_METADATA_KEY, audience)
            exchange.attributes[GATEWAY_ROUTE_ATTR] = route.build()
        }
    }

    private fun forwardedClaims(exchange: ServerWebExchange): JWTClaimsSet {
        val forwarded = slot<ServerWebExchange>()
        every { chain.filter(capture(forwarded)) } returns Mono.empty()
        filter.filter(exchange, chain).block()
        val jwt = SignedJWT.parse(forwarded.captured.request.headers.getFirst(InternalIdentityFilter.IDENTITY_HEADER))
        assertTrue(jwt.verify(ECDSAVerifier(key.toECPublicKey())))
        assertEquals("docintel-identity+jwt", jwt.header.type.type)
        return jwt.jwtClaimsSet
    }

    @Test
    fun `signs tenant, user, role, permissions, clearance and request id for the route's audience`() {
        val claims = forwardedClaims(exchange())

        assertEquals("docintel-gateway", claims.issuer)
        assertEquals(listOf("rag-service"), claims.audience)
        assertEquals("user-1", claims.subject)
        assertEquals("acme", claims.getStringClaim("tenant"))
        assertEquals("tenant_admin", claims.getStringClaim("role"))
        assertEquals(listOf("documents:read", "query:execute"), claims.getStringListClaim("roles"))
        assertEquals("confidential", claims.getStringClaim("clearance"))
        assertEquals("req-1", claims.getStringClaim("rid"))
    }

    @Test
    fun `the token is valid from the clock's now for the configured ttl`() {
        val claims = forwardedClaims(exchange())

        assertEquals(now, claims.issueTime.toInstant())
        assertEquals(now.plusSeconds(60), claims.expirationTime.toInstant())
    }

    @Test
    fun `email and name are signed when the gateway has them and absent otherwise`() {
        val with = forwardedClaims(exchange {
            header(TenantFilter.USER_EMAIL_HEADER, "a@acme.test")
            header(TenantFilter.USER_NAME_HEADER, "Ada")
        })
        assertEquals("a@acme.test", with.getStringClaim("email"))
        assertEquals("Ada", with.getStringClaim("name"))

        val without = forwardedClaims(exchange())
        assertNull(without.getClaim("email"))
        assertNull(without.getClaim("name"))
    }

    @Test
    fun `a request without a user id is signed without a subject`() {
        val request = MockServerHttpRequest.get("/api/v1/query")
            .header(RequestCorrelationFilter.REQUEST_ID_HEADER, "req-1")
            .header(TenantFilter.TENANT_HEADER, "acme")
            .build()
        val exchange = MockServerWebExchange.from(request)
        exchange.attributes[GATEWAY_ROUTE_ATTR] = Route.async().id("r").uri("http://backend:1").predicate { true }
            .metadata(InternalIdentityFilter.AUDIENCE_METADATA_KEY, "rag-service").build()

        val claims = forwardedClaims(exchange)

        assertNull(claims.subject)
        assertEquals("tenant_user", claims.getStringClaim("role"))
        assertEquals("internal", claims.getStringClaim("clearance"))
        assertEquals(emptyList(), claims.getStringListClaim("roles"))
    }

    @Test
    fun `refuses with 503 when the route names no audience or one that is not a backend`() {
        for (audience in listOf(null, "", "postgres", 7)) {
            val exchange = exchange(audience = audience)

            filter.filter(exchange, chain).block()

            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, (exchange as MockServerWebExchange).response.statusCode, "audience=$audience")
            assertContains(exchange.response.bodyAsString.block()!!, "\"code\":\"SERVICE_UNAVAILABLE\"")
        }
        verify(exactly = 0) { chain.filter(any()) }
    }

    @Test
    fun `a missing, malformed or wrong-curve key stops startup without quoting the key`() {
        assertThrows<IllegalArgumentException> { InternalIdentityProperties(privateKey = "") }
        val malformed = assertThrows<IllegalArgumentException> { InternalIdentityProperties(privateKey = "bm90LWEta2V5") }
        assertFalse("bm90LWEta2V5" in malformed.message!!)
        val p384 = base64(ECKeyGenerator(Curve.P_384).generate())
        assertThrows<IllegalArgumentException> { InternalIdentityProperties(privateKey = p384) }
    }

    @Test
    fun `a ttl of zero or more than five minutes stops startup`() {
        assertThrows<IllegalArgumentException> { InternalIdentityProperties(base64(key), Duration.ZERO) }
        assertThrows<IllegalArgumentException> { InternalIdentityProperties(base64(key), Duration.ofMinutes(6)) }
    }

    @Test
    fun `toString never reveals the key`() {
        assertFalse(base64(key) in properties.toString())
    }

    @Test
    fun `runs after TenantFilter and before OPA`() {
        assertEquals(-99, filter.order)
    }
}
