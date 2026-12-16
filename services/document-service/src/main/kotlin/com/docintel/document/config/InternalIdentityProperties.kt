package com.docintel.document.config

import com.docintel.document.filter.InternalIdentityVerifier
import com.docintel.document.filter.ServiceTokenSigner
import com.docintel.document.filter.ServiceTokenVerifier
import com.nimbusds.jose.jwk.Curve
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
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

    private fun parse(index: Int, encoded: String): ECPublicKey =
        InternalKeys.publicKey(encoded, "internal.identity.public-keys[$index]")
}

/**
 * The keys of service-to-service calls (docs/contracts/internal-auth.md).
 *
 * [publicKeys] names the backends this service accepts calls from and their keys:
 * `issuer=key[,key];issuer=key` (base64 SPKI DER, EC P-256; more than one key per issuer only
 * while that backend's key is being rotated). Empty means no backend may call this service.
 *
 * [privateKey] is this service's own key (base64 PKCS#8 DER, EC P-256), which signs its calls
 * to other backends. The service does not start without it, or with a malformed entry.
 */
@ConfigurationProperties("internal.service")
class InternalServiceProperties(publicKeys: String = "", privateKey: String = "") {

    val trustedServices: Map<String, List<ECPublicKey>> = buildMap {
        publicKeys.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
            val issuer = entry.substringBefore('=', missingDelimiterValue = "").trim()
            require(issuer.isNotEmpty()) {
                "internal.service.public-keys (INTERNAL_SERVICE_PUBLIC_KEYS) entries have the form issuer=key"
            }
            require(issuer !in this) { "internal.service.public-keys names $issuer twice" }
            val keys = entry.substringAfter('=').split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .mapIndexed { index, encoded ->
                    InternalKeys.publicKey(encoded, "internal.service.public-keys $issuer[$index]")
                }
            require(keys.isNotEmpty()) { "internal.service.public-keys has no key for $issuer" }
            // The verifier names the caller by whose key verified: a shared key would make
            // one of the two issuers unreachable.
            keys.forEach { key ->
                entries.firstOrNull { (_, listed) -> listed.any { it.w == key.w } }?.let { (owner, _) ->
                    throw IllegalArgumentException("internal.service.public-keys lists one key for $owner and $issuer")
                }
            }
            put(issuer, keys)
        }
    }

    val signingKey: ECPrivateKey = run {
        require(privateKey.isNotBlank()) {
            "internal.service.private-key (INTERNAL_SERVICE_PRIVATE_KEY) is not set; run setup.sh"
        }
        val key = try {
            KeyFactory.getInstance("EC")
                .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey.trim()))) as ECPrivateKey
        } catch (e: Exception) {
            // The cause is dropped on purpose: its message can quote key material.
            throw IllegalArgumentException("internal.service.private-key is not a base64 PKCS#8 EC private key")
        }
        require(Curve.forECParameterSpec(key.params) == Curve.P_256) {
            "internal.service.private-key is not a P-256 key"
        }
        key
    }

    override fun toString(): String = "InternalServiceProperties(trustedServices=${trustedServices.keys})"
}

internal object InternalKeys {
    /** A P-256 public key from base64 SPKI DER; [name] says which setting it came from. */
    fun publicKey(encoded: String, name: String): ECPublicKey {
        val key = try {
            KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded))) as ECPublicKey
        } catch (e: Exception) {
            throw IllegalArgumentException("$name is not a base64 SPKI DER EC public key", e)
        }
        // The named curve, not its size: secp256k1 is 256 bits too and verifies no ES256 token.
        require(Curve.forECParameterSpec(key.params) == Curve.P_256) { "$name is not a P-256 key" }
        return key
    }
}

@Configuration
@EnableConfigurationProperties(InternalIdentityProperties::class, InternalServiceProperties::class)
class InternalIdentityConfig {

    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun internalIdentityVerifier(properties: InternalIdentityProperties, clock: Clock): InternalIdentityVerifier =
        InternalIdentityVerifier(properties.verificationKeys, AUDIENCE, clock)

    @Bean
    fun serviceTokenVerifier(properties: InternalServiceProperties, clock: Clock): ServiceTokenVerifier =
        ServiceTokenVerifier(properties.trustedServices, AUDIENCE, clock)

    @Bean
    fun serviceTokenSigner(properties: InternalServiceProperties, clock: Clock): ServiceTokenSigner =
        ServiceTokenSigner(AUDIENCE, properties.signingKey, clock)

    companion object {
        /**
         * This service's name: the audience of every token it accepts (the gateway's route
         * `metadata.audience`, a calling backend's `aud`) and the issuer of the tokens it signs.
         */
        const val AUDIENCE = "document-service"
    }
}
