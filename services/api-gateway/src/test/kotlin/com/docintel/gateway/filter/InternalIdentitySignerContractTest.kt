package com.docintel.gateway.filter

import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Ties the signer to the contract's test vectors (docs/contracts/internal-auth.vectors.json,
 * copied into this module). Every backend's verifier is tested against the vector tokens, so a
 * signer that produces the same header and claims produces tokens those verifiers accept.
 */
class InternalIdentitySignerContractTest {

    private val vectors = ObjectMapper().readTree(javaClass.getResource("/internal-auth.vectors.json"))
    private val key = ECKeyGenerator(Curve.P_256).generate()

    @Test
    fun `signs the header and claims of the contract vector for the same identity and time`() {
        val expected = vectors["identity"]
        val signer = InternalIdentitySigner(
            key.toECPrivateKey(),
            Duration.ofSeconds(60),
            Clock.fixed(Instant.ofEpochSecond(vectors["issued_at"].asLong()), ZoneOffset.UTC),
        )

        val token = signer.sign(
            InternalIdentity(
                requestId = expected["request_id"].asText(),
                tenantId = expected["tenant_id"].asText(),
                userId = expected["user_id"].asText(),
                role = expected["role"].asText(),
                roles = expected["roles"].map { it.asText() },
                clearance = expected["clearance"].asText(),
                email = expected["email"].asText(),
                name = expected["name"].asText(),
            ),
            vectors["audience"].asText(),
        )

        val signed = SignedJWT.parse(token)
        val vector = SignedJWT.parse(vectors["tokens"]["gateway"].asText())
        assertTrue(signed.verify(ECDSAVerifier(key.toECPublicKey())))
        assertEquals(vector.header.toJSONObject(), signed.header.toJSONObject())
        assertEquals(vector.jwtClaimsSet.toJSONObject(), signed.jwtClaimsSet.toJSONObject())
    }
}
