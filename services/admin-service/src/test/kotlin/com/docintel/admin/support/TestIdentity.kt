package com.docintel.admin.support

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
 * Stands in for the backends around this one: a key pair per calling backend, this service's
 * own pair, and the service tokens they sign (docs/contracts/internal-auth.md).
 */
object TestServices {
    /** A backend whose key the tests hand to the verifier under its own name. */
    val documentService: ECKey = ECKeyGenerator(Curve.P_256).generate()
    val dataLoader: ECKey = ECKeyGenerator(Curve.P_256).generate()

    /** A backend this service was never given a key for. */
    val stranger: ECKey = ECKeyGenerator(Curve.P_256).generate()

    /** This service's own key pair, which signs its calls to other backends. */
    val self: ECKey = ECKeyGenerator(Curve.P_256).generate()

    val keys: Map<String, ECKey> = mapOf("document-service" to documentService, "data-loader" to dataLoader)

    /** The value of INTERNAL_SERVICE_PUBLIC_KEYS that trusts [services]. */
    fun publicKeysProperty(vararg services: String): String = services.joinToString(";") {
        "$it=" + Base64.getEncoder().encodeToString(keys.getValue(it).toECPublicKey().encoded)
    }

    /** The value of INTERNAL_SERVICE_PRIVATE_KEY for this service. */
    fun privateKeyProperty(): String = Base64.getEncoder().encodeToString(self.toECPrivateKey().encoded)

    fun trusted(vararg services: String): Map<String, List<java.security.interfaces.ECPublicKey>> =
        services.associateWith { listOf(keys.getValue(it).toECPublicKey()) }

    /** The claims a backend signs; tests remove or replace entries to build refused tokens. */
    fun claims(
        tenantId: String? = "tenant-a",
        issuer: String = "document-service",
        audience: List<String> = listOf(TestIdentity.AUDIENCE),
        issuedAt: Instant = Instant.now(),
        expiresAt: Instant = issuedAt.plusSeconds(60),
    ): JWTClaimsSet = JWTClaimsSet.Builder()
        .issuer(issuer)
        .audience(audience)
        .issueTime(Date.from(issuedAt))
        .expirationTime(Date.from(expiresAt))
        .apply { tenantId?.let { claim("tenant", it) } }
        .build()

    fun sign(claims: JWTClaimsSet, key: ECKey = documentService, type: String? = "docintel-service+jwt"): String =
        TestIdentity.sign(claims, key = key, type = type)

    /** A well-formed token of [issuer], signed with that backend's key. */
    fun token(tenantId: String? = "tenant-a", issuer: String = "document-service"): String =
        sign(claims(tenantId = tenantId, issuer = issuer), key = keys.getValue(issuer))
}

/** A request as another backend sends it: the service token it signed for this service and a tenant. */
fun MockHttpServletRequestBuilder.asService(
    tenantId: String?,
    service: String = "document-service",
): MockHttpServletRequestBuilder =
    header("X-Internal-Service-Token", TestServices.token(tenantId, service))
