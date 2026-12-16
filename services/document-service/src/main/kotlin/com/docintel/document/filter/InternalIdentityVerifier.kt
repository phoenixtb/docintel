package com.docintel.document.filter

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.security.interfaces.ECPublicKey
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The identity the gateway signed for one request (docs/contracts/internal-auth.md). Every field
 * comes from the verified token; nothing here was read from a request header.
 */
data class VerifiedIdentity(
    val tenantId: String,
    val userId: String?,
    val role: String,
    val roles: List<String>,
    val clearance: String?,
    val email: String?,
    val name: String?,
    val requestId: String?,
)

/** Outcome of [InternalIdentityVerifier.verify]: the identity, or why the token was refused. */
sealed interface IdentityVerification {
    data class Verified(val identity: VerifiedIdentity) : IdentityVerification

    /** [reason] is for the log; it never reaches the caller and never quotes the token. */
    data class Refused(val reason: String) : IdentityVerification
}

/**
 * Verifies the `X-Internal-Identity` token: an ES256 signature by one of [publicKeys], issued by
 * the gateway for [audience] (this service and no other), unexpired, with a lifetime no longer
 * than [MAX_LIFETIME].
 *
 * The algorithm and the token type are fixed before the signature is checked, so a token of
 * another kind (a user's access token, an unsigned or HMAC-signed JWT) is refused whatever key
 * material it names.
 */
class InternalIdentityVerifier(
    publicKeys: List<ECPublicKey>,
    private val audience: String,
    private val clock: Clock,
) {
    init {
        require(publicKeys.isNotEmpty()) { "At least one internal identity public key is required" }
        require(audience.isNotBlank()) { "The internal identity audience must not be blank" }
    }

    private val verifiers = publicKeys.map { ECDSAVerifier(it) }

    fun verify(token: String): IdentityVerification {
        if (token.length > MAX_TOKEN_LENGTH) return refused("token too long")
        val jwt = try {
            SignedJWT.parse(token)
        } catch (e: java.text.ParseException) {
            return refused("not a signed JWT")
        }
        if (jwt.header.algorithm != JWSAlgorithm.ES256) return refused("algorithm is not ES256")
        if (jwt.header.type != JOSEObjectType(TOKEN_TYPE)) return refused("token type is not $TOKEN_TYPE")
        if (jwt.header.criticalParams?.isNotEmpty() == true) return refused("critical header parameters")

        val signed = verifiers.any {
            try {
                jwt.verify(it)
            } catch (e: com.nimbusds.jose.JOSEException) {
                false
            }
        }
        if (!signed) return refused("signature matches no configured key")

        val claims = try {
            jwt.jwtClaimsSet
        } catch (e: java.text.ParseException) {
            return refused("claims are not a JSON object")
        }
        return try {
            checkClaims(claims)
        } catch (e: java.text.ParseException) {
            refused("a claim has the wrong type")
        }
    }

    private fun checkClaims(claims: JWTClaimsSet): IdentityVerification {
        if (claims.issuer != ISSUER) return refused("issuer is not $ISSUER")
        // Exactly this service: a token for several audiences could be replayed at each of them.
        if (claims.audience != listOf(audience)) return refused("audience is not $audience")

        val issuedAt = claims.issueTime?.toInstant() ?: return refused("no iat")
        val expiresAt = claims.expirationTime?.toInstant() ?: return refused("no exp")
        val now: Instant = clock.instant()
        if (!expiresAt.isAfter(now.minus(CLOCK_SKEW))) return refused("expired")
        if (issuedAt.isAfter(now.plus(CLOCK_SKEW))) return refused("issued in the future")
        if (Duration.between(issuedAt, expiresAt) > MAX_LIFETIME) return refused("lifetime longer than $MAX_LIFETIME")

        // A token without a tenant is authentic but unusable; TenantContextFilter refuses it with
        // its own code (TENANT_IDENTITY_MISSING), which tells the two failures apart.
        val tenant = claims.getStringClaim(CLAIM_TENANT).orEmpty()
        val role = claims.getStringClaim(CLAIM_ROLE)
        if (role.isNullOrBlank()) return refused("no role")

        return IdentityVerification.Verified(
            VerifiedIdentity(
                tenantId = tenant,
                userId = claims.subject?.takeIf { it.isNotBlank() },
                role = role,
                roles = claims.getStringListClaim(CLAIM_ROLES) ?: emptyList(),
                clearance = claims.getStringClaim(CLAIM_CLEARANCE)?.takeIf { it.isNotBlank() },
                email = claims.getStringClaim(CLAIM_EMAIL)?.takeIf { it.isNotBlank() },
                name = claims.getStringClaim(CLAIM_NAME)?.takeIf { it.isNotBlank() },
                requestId = claims.getStringClaim(CLAIM_REQUEST_ID)?.takeIf { it.isNotBlank() },
            )
        )
    }

    private fun refused(reason: String) = IdentityVerification.Refused(reason)

    companion object {
        const val ISSUER = "docintel-gateway"
        const val TOKEN_TYPE = "docintel-identity+jwt"
        const val CLAIM_TENANT = "tenant"
        const val CLAIM_ROLE = "role"
        const val CLAIM_ROLES = "roles"
        const val CLAIM_CLEARANCE = "clearance"
        const val CLAIM_EMAIL = "email"
        const val CLAIM_NAME = "name"
        const val CLAIM_REQUEST_ID = "rid"

        /** The gateway issues 60-second tokens; nothing longer than this is accepted from any key. */
        val MAX_LIFETIME: Duration = Duration.ofMinutes(5)

        /** Allowance for the clocks of two hosts; the containers of one host share a clock. */
        val CLOCK_SKEW: Duration = Duration.ofSeconds(5)

        /** A gateway token is under 1 KiB; the bound keeps a hostile header from being parsed. */
        const val MAX_TOKEN_LENGTH = 8192
    }
}
