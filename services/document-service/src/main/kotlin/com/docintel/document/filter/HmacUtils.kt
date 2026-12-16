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
     * Verify the service token of another backend: HMAC(":" + tenantId + ":", secret), which
     * signs the tenant the caller acts for and nothing else (docs/contracts/internal-auth.md).
     *
     * A tenant id containing ':' is refused: the message is the tenant between two separators,
     * and a separator inside it would make the signed bytes ambiguous.
     */
    fun verifyService(token: String, tenantId: String, secret: String): Boolean {
        if (SEPARATOR in tenantId) return false
        val expected = compute("$SEPARATOR$tenantId$SEPARATOR", secret)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8),
        )
    }
}
