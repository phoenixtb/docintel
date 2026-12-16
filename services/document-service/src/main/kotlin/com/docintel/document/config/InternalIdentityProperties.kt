package com.docintel.document.config

import com.docintel.document.filter.InternalIdentityVerifier
import com.nimbusds.jose.jwk.Curve
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.util.Base64

/**
 * The public keys the `X-Internal-Identity` token is verified with
 * (docs/contracts/internal-auth.md).
 *
 * [publicKeys] is a comma-separated list of base64 SPKI DER keys, EC P-256. More than one is
 * configured only while the gateway's key is being rotated. The service does not start without
 * a usable key: it could then accept no request from the gateway.
 */
@ConfigurationProperties("internal.identity")
class InternalIdentityProperties(publicKeys: String = "") {

    val verificationKeys: List<ECPublicKey> = publicKeys.split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapIndexed { index, encoded -> parse(index, encoded) }
        .also {
            require(it.isNotEmpty()) {
                "internal.identity.public-keys (INTERNAL_IDENTITY_PUBLIC_KEYS) is not set"
            }
        }

    private fun parse(index: Int, encoded: String): ECPublicKey {
        val key = try {
            KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded))) as ECPublicKey
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "internal.identity.public-keys[$index] is not a base64 SPKI DER EC public key", e,
            )
        }
        // The named curve, not its size: secp256k1 is 256 bits too and verifies no ES256 token.
        require(Curve.forECParameterSpec(key.params) == Curve.P_256) {
            "internal.identity.public-keys[$index] is not a P-256 key"
        }
        return key
    }
}

@Configuration
@EnableConfigurationProperties(InternalIdentityProperties::class)
class InternalIdentityConfig {

    @Bean
    fun internalIdentityVerifier(properties: InternalIdentityProperties): InternalIdentityVerifier =
        InternalIdentityVerifier(properties.verificationKeys, AUDIENCE, Clock.systemUTC())

    companion object {
        /** The name the gateway issues tokens for on routes to this service (`metadata.audience`). */
        const val AUDIENCE = "document-service"
    }
}
