package com.docintel.document.filter

import com.docintel.document.support.TestIdentity
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jwt.JWTClaimsSet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

class InternalIdentityVerifierTest {

    private val now: Instant = Instant.parse("2026-01-15T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val verifier = verifierFor(TestIdentity.gatewayKey.toECPublicKey())

    private fun verifierFor(vararg keys: ECPublicKey) =
        InternalIdentityVerifier(keys.toList(), TestIdentity.AUDIENCE, clock)

    private fun claims(
        tenantId: String? = "tenant-a",
        userId: String? = "user-1",
        role: String? = "tenant_admin",
        roles: List<String> = listOf("documents:r", "documents:w"),
        audience: List<String> = listOf(TestIdentity.AUDIENCE),
        issuer: String = "docintel-gateway",
        issuedAt: Instant = now,
        expiresAt: Instant = issuedAt.plusSeconds(60),
    ) = TestIdentity.claims(
        tenantId = tenantId, userId = userId, role = role, roles = roles, audience = audience,
        issuer = issuer, issuedAt = issuedAt, expiresAt = expiresAt,
    )

    private fun assertRefused(token: String, reason: String, verifier: InternalIdentityVerifier = this.verifier) {
        assertEquals(IdentityVerification.Refused(reason), verifier.verify(token))
    }

    private fun verified(token: String, verifier: InternalIdentityVerifier = this.verifier): VerifiedIdentity =
        assertInstanceOf(IdentityVerification.Verified::class.java, verifier.verify(token)).identity

    @Test
    fun `returns every signed field of a valid token`() {
        val token = TestIdentity.sign(
            JWTClaimsSet.Builder(claims()).claim("email", "a@example.test").claim("name", "Ada").build()
        )

        assertEquals(
            VerifiedIdentity(
                tenantId = "tenant-a", userId = "user-1", role = "tenant_admin",
                roles = listOf("documents:r", "documents:w"), clearance = "internal",
                email = "a@example.test", name = "Ada", requestId = "req-1",
            ),
            verified(token),
        )
    }

    @Test
    fun `accepts a token without a user, as a machine token has none`() {
        assertNull(verified(TestIdentity.sign(claims(userId = null))).userId)
    }

    @Test
    fun `passes on a token without a tenant with an empty tenant, for the tenant filter to refuse`() {
        assertEquals("", verified(TestIdentity.sign(claims(tenantId = null))).tenantId)
    }

    @Test
    fun `refuses a token signed by a key that is not configured`() {
        assertRefused(TestIdentity.sign(claims(), key = TestIdentity.foreignKey), "signature matches no configured key")
    }

    @Test
    fun `accepts a token signed by any configured key, so a key can be rotated`() {
        val both = verifierFor(TestIdentity.foreignKey.toECPublicKey(), TestIdentity.gatewayKey.toECPublicKey())

        assertEquals("tenant-a", verified(TestIdentity.sign(claims()), both).tenantId)
        assertEquals("tenant-a", verified(TestIdentity.sign(claims(), key = TestIdentity.foreignKey), both).tenantId)
    }

    @Test
    fun `refuses a token whose payload was changed after signing`() {
        val (header, _, signature) = TestIdentity.sign(claims(role = "tenant_user")).split('.')
        val forgedPayload = Base64URL.encode(claims(role = "platform_admin").toString()).toString()

        assertRefused("$header.$forgedPayload.$signature", "signature matches no configured key")
    }

    @Test
    fun `refuses a token issued for another service`() {
        assertRefused(TestIdentity.sign(claims(audience = listOf("rag-service"))), "audience is not document-service")
    }

    @Test
    fun `refuses a token issued for several services, this one among them`() {
        assertRefused(
            TestIdentity.sign(claims(audience = listOf("document-service", "rag-service"))),
            "audience is not document-service",
        )
    }

    @Test
    fun `refuses a token without an audience`() {
        assertRefused(TestIdentity.sign(claims(audience = emptyList())), "audience is not document-service")
    }

    @Test
    fun `refuses a token from another issuer`() {
        assertRefused(TestIdentity.sign(claims(issuer = "someone-else")), "issuer is not docintel-gateway")
    }

    @Test
    fun `refuses an expired token`() {
        assertRefused(TestIdentity.sign(claims(issuedAt = now.minusSeconds(66))), "expired")
    }

    @Test
    fun `accepts a token that expired within the clock skew`() {
        assertEquals("tenant-a", verified(TestIdentity.sign(claims(issuedAt = now.minusSeconds(63)))).tenantId)
    }

    @Test
    fun `refuses a token issued in the future`() {
        assertRefused(TestIdentity.sign(claims(issuedAt = now.plusSeconds(30))), "issued in the future")
    }

    @Test
    fun `refuses a token valid for longer than five minutes`() {
        assertRefused(
            TestIdentity.sign(claims(expiresAt = now.plusSeconds(301))),
            "lifetime longer than PT5M",
        )
    }

    @Test
    fun `refuses a token without an expiry or an issue time`() {
        val noExpiry = JWTClaimsSet.Builder(claims()).expirationTime(null).build()
        val noIssueTime = JWTClaimsSet.Builder(claims()).issueTime(null).build()

        assertRefused(TestIdentity.sign(noExpiry), "no exp")
        assertRefused(TestIdentity.sign(noIssueTime), "no iat")
    }

    @Test
    fun `refuses a token without a role`() {
        assertRefused(TestIdentity.sign(claims(role = null)), "no role")
    }

    @Test
    fun `refuses a claim of the wrong type`() {
        val rolesAsString = JWTClaimsSet.Builder(claims()).claim("roles", "documents:delete_all").build()
        val tenantAsNumber = JWTClaimsSet.Builder(claims()).claim("tenant", 7).build()

        assertRefused(TestIdentity.sign(rolesAsString), "a claim has the wrong type")
        assertRefused(TestIdentity.sign(tenantAsNumber), "a claim has the wrong type")
    }

    @Test
    fun `refuses the JSON types the Python verifier refuses, which Nimbus would convert`() {
        val base = claims().toJSONObject()

        assertRefused(signedPayload(base + ("sub" to 123)), "a claim has the wrong type")
        assertRefused(signedPayload(base + ("roles" to null)), "a claim has the wrong type")
        assertRefused(signedPayload(base + ("roles" to listOf("documents:read", 7))), "a claim has the wrong type")
        assertRefused(signedPayload(base + ("exp" to (base["exp"] as Long) + 0.5)), "a claim has the wrong type")
        assertRefused(signedPayload(base + ("iat" to "now")), "a claim has the wrong type")
    }

    @Test
    fun `refuses a token type that differs only in case`() {
        assertRefused(
            TestIdentity.sign(claims(), type = "DOCINTEL-IDENTITY+JWT"),
            "token type is not docintel-identity+jwt",
        )
    }

    /** A token over exactly this payload: JWTClaimsSet.Builder would normalise the odd types away. */
    private fun signedPayload(payload: Map<String, Any?>): String {
        val header = JWSHeader.Builder(JWSAlgorithm.ES256)
            .type(com.nimbusds.jose.JOSEObjectType("docintel-identity+jwt")).build()
        return JWSObject(header, Payload(ObjectMapper().writeValueAsString(payload)))
            .apply { sign(ECDSASigner(TestIdentity.gatewayKey)) }.serialize()
    }

    @Test
    fun `refuses a JWT of another type, such as a user's access token`() {
        assertRefused(TestIdentity.sign(claims(), type = "JWT"), "token type is not docintel-identity+jwt")
        assertRefused(TestIdentity.sign(claims(), type = null), "token type is not docintel-identity+jwt")
    }

    @Test
    fun `refuses a token signed with HMAC, using the public key bytes as the secret`() {
        // The classic algorithm confusion: the public key is not secret, so anyone can do this.
        val publicKeyBytes = TestIdentity.gatewayKey.toECPublicKey().encoded
        val token = TestIdentity.sign(claims(), algorithm = JWSAlgorithm.HS256, signer = MACSigner(publicKeyBytes))

        assertRefused(token, "algorithm is not ES256")
    }

    @Test
    fun `refuses a token signed with another curve`() {
        val p384 = ECKeyGenerator(Curve.P_384).generate()
        val token = TestIdentity.sign(claims(), algorithm = JWSAlgorithm.ES384, signer = ECDSASigner(p384))

        assertRefused(token, "algorithm is not ES256")
    }

    @Test
    fun `refuses an unsigned token`() {
        val header = Base64URL.encode("""{"alg":"none","typ":"docintel-identity+jwt"}""")
        val payload = Base64URL.encode(claims().toString())

        assertRefused("$header.$payload.", "not a signed JWT")
    }

    @Test
    fun `refuses a signed object whose payload is not a claims object`() {
        val header = JWSHeader.Builder(JWSAlgorithm.ES256)
            .type(com.nimbusds.jose.JOSEObjectType("docintel-identity+jwt")).build()
        val jws = JWSObject(header, Payload("not json")).apply { sign(ECDSASigner(TestIdentity.gatewayKey)) }

        assertRefused(jws.serialize(), "claims are not a JSON object")
    }

    @Test
    fun `refuses text that is not a token, and an oversized header`() {
        assertRefused("not-a-token", "not a signed JWT")
        assertRefused("", "not a signed JWT")
        assertRefused("a".repeat(InternalIdentityVerifier.MAX_TOKEN_LENGTH + 1), "token too long")
    }

    // ---- Contract vectors: the same tokens every signer and verifier is tested against --------

    private val vectors = ObjectMapper().readTree(javaClass.getResource("/internal-auth.vectors.json"))
    private val vectorKey = KeyFactory.getInstance("EC").generatePublic(
        X509EncodedKeySpec(Base64.getDecoder().decode(vectors["public_key"].asText()))
    ) as ECPublicKey

    private fun vectorVerifier(at: String, audience: String = vectors["audience"].asText()) = InternalIdentityVerifier(
        listOf(vectorKey), audience, Clock.fixed(Instant.ofEpochSecond(vectors[at].asLong()), ZoneOffset.UTC),
    )

    @ParameterizedTest(name = "signed by {0}")
    @ValueSource(strings = ["gateway", "python"])
    fun `verifies the contract vector whichever library signed it`(signer: String) {
        val expected = vectors["identity"]

        assertEquals(
            VerifiedIdentity(
                tenantId = expected["tenant_id"].asText(),
                userId = expected["user_id"].asText(),
                role = expected["role"].asText(),
                roles = expected["roles"].map { it.asText() },
                clearance = expected["clearance"].asText(),
                email = expected["email"].asText(),
                name = expected["name"].asText(),
                requestId = expected["request_id"].asText(),
            ),
            verified(vectors["tokens"][signer].asText(), vectorVerifier(at = "valid_at")),
        )
    }

    @ParameterizedTest(name = "signed by {0}")
    @ValueSource(strings = ["gateway", "python"])
    fun `refuses the contract vector once expired and for another audience`(signer: String) {
        val token = vectors["tokens"][signer].asText()

        assertRefused(token, "expired", vectorVerifier(at = "expired_at"))
        assertRefused(token, "audience is not rag-service", vectorVerifier(at = "valid_at", audience = "rag-service"))
    }

    @Test
    fun `cannot be built without a key or an audience`() {
        assertThrows(IllegalArgumentException::class.java) {
            InternalIdentityVerifier(emptyList(), TestIdentity.AUDIENCE, clock)
        }
        assertThrows(IllegalArgumentException::class.java) {
            InternalIdentityVerifier(listOf(TestIdentity.gatewayKey.toECPublicKey()), " ", clock)
        }
    }
}
