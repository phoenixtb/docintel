package com.docintel.document.filter

import com.docintel.document.support.TestIdentity
import com.docintel.document.support.TestServices
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ServiceTokenTest {

    private val now: Instant = Instant.parse("2026-01-15T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun verifier(vararg trusted: String = arrayOf("admin-service", "data-loader"), at: Instant = now) =
        ServiceTokenVerifier(TestServices.trusted(*trusted), TestIdentity.AUDIENCE, Clock.fixed(at, ZoneOffset.UTC))

    private fun claims(
        tenantId: String? = "tenant-a",
        issuer: String = "admin-service",
        audience: List<String> = listOf(TestIdentity.AUDIENCE),
        issuedAt: Instant = now,
        expiresAt: Instant = issuedAt.plusSeconds(60),
    ) = TestServices.claims(tenantId, issuer, audience, issuedAt, expiresAt)

    private fun assertRefused(token: String, reason: String, verifier: ServiceTokenVerifier = verifier()) {
        assertEquals(ServiceVerification.Refused(reason), verifier.verify(token))
    }

    private fun verified(token: String, verifier: ServiceTokenVerifier = verifier()): VerifiedService =
        assertInstanceOf(ServiceVerification.Verified::class.java, verifier.verify(token)).caller

    // ---- Verifier -----------------------------------------------------------------------------

    @Test
    fun `yields the backend whose key signed the token and the tenant it names`() {
        val token = TestServices.sign(claims(tenantId = "tenant-a", issuer = "data-loader"), key = TestServices.dataLoader)

        assertEquals(VerifiedService("data-loader", "tenant-a"), verified(token))
    }

    @Test
    fun `passes on a token without a tenant, or with a blank one, as a caller without a tenant`() {
        assertEquals("", verified(TestServices.sign(claims(tenantId = null))).tenantId)
        assertEquals("", verified(TestServices.sign(claims(tenantId = "  "))).tenantId)
    }

    @Test
    fun `refuses a backend it was given no key for`() {
        val token = TestServices.sign(claims(issuer = "rag-service"), key = TestServices.stranger)

        assertRefused(token, "signature matches no configured key")
    }

    @Test
    fun `refuses a trusted backend that signs as another`() {
        val token = TestServices.sign(claims(issuer = "admin-service"), key = TestServices.dataLoader)

        assertRefused(token, "issuer is not data-loader")
    }

    @Test
    fun `refuses every token when no backend is trusted`() {
        assertRefused(TestServices.sign(claims()), "this service accepts no service callers", verifier(trusted = arrayOf()))
    }

    @Test
    fun `refuses a token signed for another backend or for several`() {
        assertRefused(TestServices.sign(claims(audience = listOf("rag-service"))), "audience is not document-service")
        assertRefused(
            TestServices.sign(claims(audience = listOf(TestIdentity.AUDIENCE, "rag-service"))),
            "audience is not document-service",
        )
    }

    @Test
    fun `refuses an expired token, one from the future and one valid too long`() {
        assertRefused(TestServices.sign(claims(issuedAt = now.minusSeconds(66))), "expired")
        assertRefused(TestServices.sign(claims(issuedAt = now.plusSeconds(6))), "issued in the future")
        assertRefused(
            TestServices.sign(claims(expiresAt = now.plusSeconds(301))),
            "lifetime longer than ${SignedTokenChecks.MAX_LIFETIME}",
        )
    }

    @Test
    fun `accepts a token within the clock skew on either side`() {
        verified(TestServices.sign(claims(issuedAt = now.minusSeconds(64))))
        verified(TestServices.sign(claims(issuedAt = now.plusSeconds(4))))
    }

    @Test
    fun `refuses the gateway's identity token, even from a key trusted as a backend`() {
        val identity = TestIdentity.sign(TestIdentity.claims(issuedAt = now), key = TestServices.adminService)

        assertRefused(identity, "token type is not docintel-service+jwt")
    }

    @Test
    fun `refuses a tenant that is not a string and a fractional time`() {
        val base = claims().toJSONObject()

        assertRefused(signedPayload(base + ("tenant" to 7)), "a claim has the wrong type")
        assertRefused(signedPayload(base + ("exp" to (base["exp"] as Long) + 0.5)), "a claim has the wrong type")
    }

    @Test
    fun `refuses a time chosen to wrap into the validity window when Nimbus converts it to milliseconds`() {
        // Nimbus computes seconds * 1000 as a long without an overflow check: this iat lands on
        // `now` after the wrap. The Python verifier compares the number itself and refuses it.
        val wrapsToNow = now.epochSecond + 18_446_744_073_709_552L // 2^64 / 1000, rounded up
        val base = claims().toJSONObject()

        assertRefused(
            signedPayload(base + ("iat" to wrapsToNow) + ("exp" to wrapsToNow + 60)), "a claim has the wrong type",
        )
        assertRefused(
            signedPayload(base + ("exp" to SignedTokenChecks.MAX_EPOCH_SECONDS + 1)), "a claim has the wrong type",
        )
        assertRefused(signedPayload(base + ("iat" to -1L)), "a claim has the wrong type")
    }

    @Test
    fun `refuses a token whose header names critical parameters, even an empty list of them`() {
        val header = JWSHeader.Builder(JWSAlgorithm.ES256)
            .type(com.nimbusds.jose.JOSEObjectType(ServiceToken.TOKEN_TYPE))
        val critical = header.criticalParams(setOf("exp")).customParam("exp", 1).build()
        val signed = JWSObject(critical, Payload(claims().toJSONObject()))
            .apply { sign(ECDSASigner(TestServices.keys.values.first())) }.serialize()
        val emptyList = rawHeaderToken("""{"alg":"ES256","typ":"docintel-service+jwt","crit":[]}""")

        assertRefused(signed, "critical header parameters")
        assertRefused(emptyList, "critical header parameters")
    }

    /** A token with exactly this header text; its signature is not what refuses it. */
    private fun rawHeaderToken(headerJson: String): String {
        val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
        val parts = TestServices.sign(claims()).split(".")
        return encoder.encodeToString(headerJson.toByteArray()) + "." + parts[1] + "." + parts[2]
    }

    @Test
    fun `refuses text that is not a token`() {
        assertRefused("not-a-token", "not a signed JWT")
        assertRefused("5f2b6c1d".repeat(8), "not a signed JWT")
        assertRefused("a".repeat(SignedTokenChecks.MAX_TOKEN_LENGTH + 1), "token too long")
    }

    /** A token over exactly this payload: JWTClaimsSet.Builder would normalise the odd types away. */
    private fun signedPayload(payload: Map<String, Any?>): String {
        val header = JWSHeader.Builder(JWSAlgorithm.ES256)
            .type(com.nimbusds.jose.JOSEObjectType(ServiceToken.TOKEN_TYPE)).build()
        return JWSObject(header, Payload(ObjectMapper().writeValueAsString(payload)))
            .apply { sign(ECDSASigner(TestServices.adminService)) }.serialize()
    }

    // ---- Contract vectors: the same tokens every signer and verifier is tested against --------

    private val vectors = ObjectMapper().readTree(javaClass.getResource("/internal-auth.vectors.json"))
    private val vector = vectors["service"]
    private val vectorKeys = mapOf(
        vector["issuer"].asText() to listOf(
            java.security.KeyFactory.getInstance("EC").generatePublic(
                java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(vector["public_key"].asText()))
            ) as java.security.interfaces.ECPublicKey
        )
    )

    private fun vectorVerifier(at: String, audience: String = vector["audience"].asText()) = ServiceTokenVerifier(
        vectorKeys, audience, Clock.fixed(Instant.ofEpochSecond(vectors[at].asLong()), ZoneOffset.UTC),
    )

    @org.junit.jupiter.params.ParameterizedTest(name = "signed by {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = ["kotlin", "python"])
    fun `verifies the service contract vector whichever library signed it`(signer: String) {
        val token = vector["tokens"][signer].asText()

        assertEquals(
            VerifiedService(vector["issuer"].asText(), vector["tenant"].asText()),
            verified(token, vectorVerifier(at = "valid_at")),
        )
        assertRefused(token, "expired", vectorVerifier(at = "expired_at"))
        assertRefused(token, "audience is not rag-service", vectorVerifier(at = "valid_at", audience = "rag-service"))
    }

    @Test
    fun `the signer produces the header and claims of the service contract vector`() {
        val issuedAt = Clock.fixed(Instant.ofEpochSecond(vectors["issued_at"].asLong()), ZoneOffset.UTC)
        val signed = SignedJWT.parse(
            ServiceTokenSigner(vector["issuer"].asText(), TestServices.self.toECPrivateKey(), issuedAt)
                .sign(vector["audience"].asText(), vector["tenant"].asText())
        )

        for (signer in listOf("kotlin", "python")) {
            val expected = SignedJWT.parse(vector["tokens"][signer].asText())
            assertEquals(expected.jwtClaimsSet.toJSONObject(), signed.jwtClaimsSet.toJSONObject())
            assertEquals(expected.header.algorithm, signed.header.algorithm)
            assertEquals(expected.header.type.type, signed.header.type.type)
        }
    }

    // ---- Signer -------------------------------------------------------------------------------

    @Test
    fun `signs a token naming this service, one backend and the tenant, valid for sixty seconds`() {
        val signer = ServiceTokenSigner("document-service", TestServices.self.toECPrivateKey(), clock)

        val jwt = SignedJWT.parse(signer.sign("ingestion-service", "tenant-a"))

        assertEquals(JWSAlgorithm.ES256, jwt.header.algorithm)
        assertEquals("docintel-service+jwt", jwt.header.type.type)
        assertEquals(
            JWTClaimsSet.Builder()
                .issuer("document-service").audience("ingestion-service").claim("tenant", "tenant-a")
                .issueTime(java.util.Date.from(now)).expirationTime(java.util.Date.from(now.plusSeconds(60)))
                .build().toJSONObject(),
            jwt.jwtClaimsSet.toJSONObject(),
        )
    }

    @Test
    fun `a token it signs is accepted by the backend it names and by no other`() {
        val signer = ServiceTokenSigner("document-service", TestServices.self.toECPrivateKey(), clock)
        val trustingThis = mapOf("document-service" to listOf(TestServices.self.toECPublicKey()))
        val token = signer.sign("ingestion-service", "tenant-a")

        assertEquals(
            ServiceVerification.Verified(VerifiedService("document-service", "tenant-a")),
            ServiceTokenVerifier(trustingThis, "ingestion-service", clock).verify(token),
        )
        assertEquals(
            ServiceVerification.Refused("audience is not rag-service"),
            ServiceTokenVerifier(trustingThis, "rag-service", clock).verify(token),
        )
    }

    @Test
    fun `leaves the tenant claim out when the call acts for no tenant`() {
        val signer = ServiceTokenSigner("document-service", TestServices.self.toECPrivateKey(), clock)

        val claims = SignedJWT.parse(signer.sign("ingestion-service", "")).jwtClaimsSet

        assertEquals(null, claims.getClaim("tenant"))
    }
}
