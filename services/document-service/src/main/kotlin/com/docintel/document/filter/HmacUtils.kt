package com.docintel.document.filter

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object HmacUtils {
    private const val ALGORITHM = "HmacSHA256"
    private const val SEPARATOR = ':'

    /**
     * Compute HMAC-SHA256 of [message] using [secret] and return a hex string.
     * Mirrors the Python implementation in docintel_common.internal_auth.
     */
    fun compute(message: String, secret: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), ALGORITHM))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Verify a token from the gateway:  HMAC(requestId:tenantId:userId, secret)
     * or from another service:          HMAC("":tenantId:"",            secret)
     * for exactly these field values.
     *
     * The fields are joined with ':' unescaped, so a ':' inside any of them would let one
     * signed message verify as a different (request, tenant, user) triple: "x:victim:acme:u7"
     * reads both as (x:victim, acme, u7) and as (x, victim, acme:u7). A field containing ':'
     * is therefore refused (docs/contracts/internal-auth.md).
     */
    fun verify(
        token: String,
        requestId: String,
        tenantId: String,
        userId: String,
        secret: String,
    ): Boolean {
        if (listOf(requestId, tenantId, userId).any { SEPARATOR in it }) return false
        val expected = compute("$requestId:$tenantId:$userId", secret)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8),
        )
    }
}
