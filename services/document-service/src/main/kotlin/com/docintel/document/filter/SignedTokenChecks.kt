package com.docintel.document.filter

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSVerifier
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.text.ParseException
import java.time.Duration
import java.time.Instant

/**
 * The checks the gateway's identity token and a backend's service token share
 * (docs/contracts/internal-auth.md, "Verification"): size, shape, algorithm, token type,
 * signature, issuer, audience and the validity window.
 */
object SignedTokenChecks {

    /** Tokens are issued for 60 seconds; nothing longer than this is accepted from any key. */
    val MAX_LIFETIME: Duration = Duration.ofMinutes(5)

    /** Allowance for the clocks of two hosts; the containers of one host share a clock. */
    val CLOCK_SKEW: Duration = Duration.ofSeconds(5)

    /** A token is under 1 KiB; the bound keeps a hostile header from being parsed. */
    const val MAX_TOKEN_LENGTH = 8192

    sealed interface Parsed {
        data class Token(val jwt: SignedJWT) : Parsed
        data class Refused(val reason: String) : Parsed
    }

    /**
     * Fixes the algorithm and the token type before any key touches the token, so a token of
     * another kind (a user's access token, the other internal token, an unsigned or HMAC-signed
     * JWT) is refused whatever key material it names.
     */
    fun parse(token: String, tokenType: String): Parsed {
        if (token.length > MAX_TOKEN_LENGTH) return Parsed.Refused("token too long")
        val jwt = try {
            SignedJWT.parse(token)
        } catch (e: ParseException) {
            return Parsed.Refused("not a signed JWT")
        }
        if (jwt.header.algorithm != JWSAlgorithm.ES256) return Parsed.Refused("algorithm is not ES256")
        // Compared as a string: Nimbus compares token types without regard to case.
        if (jwt.header.type?.type != tokenType) return Parsed.Refused("token type is not $tokenType")
        // Present at all, whatever its value: no token of ours carries one.
        if (jwt.header.toBase64URL().decodeToString().let { JSONObjectUtils.parse(it) }.containsKey("crit")) {
            return Parsed.Refused("critical header parameters")
        }
        return Parsed.Token(jwt)
    }

    fun signedByAny(jwt: SignedJWT, verifiers: List<JWSVerifier>): Boolean = verifiers.any {
        try {
            jwt.verify(it)
        } catch (e: JOSEException) {
            false
        }
    }

    /** 9999-12-31T23:59:59Z. Beyond it Nimbus's seconds-to-milliseconds multiplication can wrap. */
    const val MAX_EPOCH_SECONDS = 253_402_300_799L

    /**
     * `iat` and `exp` as whole epoch seconds, checked on the payload as it was signed: Nimbus
     * would truncate a fraction, the Python verifier refuses it, and the two must agree. The
     * range matters as much as the type: Nimbus multiplies by 1000 without an overflow check,
     * so a number chosen to wrap would read as a time near now, where Python compares it exactly.
     */
    fun hasWholeSecondTimes(payload: Map<String, Any?>): Boolean =
        listOf("iat", "exp").all { name ->
            when (val value = payload[name]) {
                null -> true
                is Long -> value in 0..MAX_EPOCH_SECONDS
                is Int -> value >= 0
                else -> false
            }
        }

    /** Why the registered claims refuse the token, or null when they hold. */
    fun registeredClaimsRefusal(claims: JWTClaimsSet, issuer: String, audience: String, now: Instant): String? {
        if (claims.issuer != issuer) return "issuer is not $issuer"
        // Exactly this service: a token for several audiences could be replayed at each of them.
        if (claims.audience != listOf(audience)) return "audience is not $audience"

        val issuedAt = claims.issueTime?.toInstant() ?: return "no iat"
        val expiresAt = claims.expirationTime?.toInstant() ?: return "no exp"
        if (!expiresAt.isAfter(now.minus(CLOCK_SKEW))) return "expired"
        if (issuedAt.isAfter(now.plus(CLOCK_SKEW))) return "issued in the future"
        if (Duration.between(issuedAt, expiresAt) > MAX_LIFETIME) return "lifetime longer than $MAX_LIFETIME"
        return null
    }
}
