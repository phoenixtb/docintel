package com.docintel.gateway.config

import com.nimbusds.jose.jwk.Curve
import org.springframework.boot.context.properties.ConfigurationProperties
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.util.Base64

/**
 * The key the gateway signs the internal identity token with. Bound from
 * `docintel.security.internal-identity.*` (fed by INTERNAL_IDENTITY_PRIVATE_KEY).
 *
 * The key is parsed here, at binding: a missing or malformed key stops the gateway at startup
 * instead of at the first request. Only the gateway holds it; backends hold the public half.
 *
 * @property privateKey EC P-256 private key, base64 of its PKCS#8 DER encoding.
 * @property ttl how long a token is valid after it is issued. A backend checks it once, when
 *   the request arrives, so it bounds replay of a captured token, not the length of a response.
 */
@ConfigurationProperties("docintel.security.internal-identity")
data class InternalIdentityProperties(
    val privateKey: String = "",
    val ttl: Duration = Duration.ofSeconds(60),
) {
    val signingKey: ECPrivateKey

    init {
        require(privateKey.isNotBlank()) {
            "docintel.security.internal-identity.private-key must be set (INTERNAL_IDENTITY_PRIVATE_KEY; run setup.sh)"
        }
        require(!ttl.isNegative && !ttl.isZero && ttl <= MAX_TTL) {
            "docintel.security.internal-identity.ttl must be between 1 second and $MAX_TTL"
        }
        signingKey = try {
            val der = Base64.getDecoder().decode(privateKey.trim())
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)) as ECPrivateKey
        } catch (e: Exception) {
            // The cause is dropped on purpose: its message can quote key material.
            throw IllegalArgumentException(
                "docintel.security.internal-identity.private-key is not a base64 PKCS#8 EC private key"
            )
        }
        // The named curve, not its size: secp256k1 is 256 bits too and cannot sign ES256.
        require(Curve.forECParameterSpec(signingKey.params) == Curve.P_256) {
            "docintel.security.internal-identity.private-key must be a P-256 key"
        }
    }

    override fun toString(): String = "InternalIdentityProperties(ttl=$ttl)"

    companion object {
        val MAX_TTL: Duration = Duration.ofMinutes(5)
    }
}
