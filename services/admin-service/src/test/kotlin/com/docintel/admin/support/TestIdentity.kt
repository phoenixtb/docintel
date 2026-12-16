package com.docintel.admin.support

import com.docintel.admin.filter.HmacUtils
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSSigner
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import java.time.Instant
import java.util.Base64
import java.util.Date

/** internal.gateway.secret in src/test/resources/application-test.yml. */
const val TEST_SECRET = "test-internal-secret"

/**
 * Stands in for the gateway in tests: a P-256 key pair generated per JVM, whose public half
 * BaseIntegrationTest configures as `internal.identity.public-keys`, and tokens signed with it.
 */
object TestIdentity {
    const val AUDIENCE = "admin-service"

    val gatewayKey: ECKey = ECKeyGenerator(Curve.P_256).generate()

    /** A key the service was never told about. */
    val foreignKey: ECKey = ECKeyGenerator(Curve.P_256).generate()

    /** The value of INTERNAL_IDENTITY_PUBLIC_KEYS for [keys]. */
    fun publicKeysProperty(vararg keys: ECKey = arrayOf(gatewayKey)): String =
        keys.joinToString(",") { Base64.getEncoder().encodeToString(it.toECPublicKey().encoded) }

    /** The claims the gateway signs; tests remove or replace entries to build refused tokens. */
    fun claims(
        tenantId: String? = "tenant-a",
        userId: String? = "user-1",
        role: String? = "tenant_user",
        roles: List<String> = emptyList(),
        audience: List<String> = listOf(AUDIENCE),
        issuer: String = "docintel-gateway",
        issuedAt: Instant = Instant.now(),
        expiresAt: Instant = issuedAt.plusSeconds(60),
        clearance: String? = "internal",
        requestId: String? = "req-1",
    ): JWTClaimsSet = JWTClaimsSet.Builder()
        .issuer(issuer)
        .audience(audience)
        .issueTime(Date.from(issuedAt))
        .expirationTime(Date.from(expiresAt))
        .claim("roles", roles)
        .apply {
            tenantId?.let { claim("tenant", it) }
            userId?.let { subject(it) }
            role?.let { claim("role", it) }
            clearance?.let { claim("clearance", it) }
            requestId?.let { claim("rid", it) }
        }
        .build()

    fun sign(
        claims: JWTClaimsSet,
        key: ECKey = gatewayKey,
        type: String? = "docintel-identity+jwt",
        algorithm: JWSAlgorithm = JWSAlgorithm.ES256,
        signer: JWSSigner = ECDSASigner(key),
    ): String {
        val header = JWSHeader.Builder(algorithm).apply { type?.let { type(JOSEObjectType(it)) } }.build()
        return SignedJWT(header, claims).apply { sign(signer) }.serialize()
    }

    fun token(
        tenantId: String? = "tenant-a",
        userId: String? = "user-1",
        role: String = "tenant_user",
        roles: List<String> = emptyList(),
    ): String = sign(claims(tenantId = tenantId, userId = userId, role = role, roles = roles))
}

/** A request as the gateway forwards it for a user: the signed identity token and nothing else. */
fun MockHttpServletRequestBuilder.asGatewayUser(
    tenantId: String?,
    role: String,
    userId: String? = "user-caller",
    roles: List<String> = emptyList(),
): MockHttpServletRequestBuilder =
    header("X-Internal-Identity", TestIdentity.token(tenantId, userId, role, roles))

/**
 * A request as another backend sends it: the tenant it acts for and the service token over it.
 * [role] adds an X-User-Role header, which nothing signs and admin-service must ignore.
 */
fun MockHttpServletRequestBuilder.asService(tenantId: String, role: String? = null): MockHttpServletRequestBuilder =
    header("X-Tenant-Id", tenantId)
        .header("X-Internal-Service-Token", HmacUtils.compute(":$tenantId:", TEST_SECRET))
        .apply { if (role != null) header("X-User-Role", role) }
