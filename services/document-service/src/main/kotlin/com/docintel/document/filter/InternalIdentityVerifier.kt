package com.docintel.document.filter

import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jwt.JWTClaimsSet
import java.security.interfaces.ECPublicKey
import java.time.Clock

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
 * than [SignedTokenChecks.MAX_LIFETIME].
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
        val jwt = when (val parsed = SignedTokenChecks.parse(token, TOKEN_TYPE)) {
            is SignedTokenChecks.Parsed.Refused -> return refused(parsed.reason)
            is SignedTokenChecks.Parsed.Token -> parsed.jwt
        }
        if (!SignedTokenChecks.signedByAny(jwt, verifiers)) return refused("signature matches no configured key")

        val payload = jwt.payload.toJSONObject() ?: return refused("claims are not a JSON object")
        if (!hasContractTypes(payload)) return refused("a claim has the wrong type")
        return try {
            checkClaims(jwt.jwtClaimsSet)
        } catch (e: java.text.ParseException) {
            refused("a claim has the wrong type")
        }
    }

    /**
     * The JSON types the contract fixes, checked on the payload as it was signed. Nimbus's typed
     * accessors are more lenient than the Python verifier (a numeric `sub` becomes a string, a
     * null list is an empty one); both verifiers must refuse the same tokens, so the leniency is
     * closed here.
     */
    private fun hasContractTypes(payload: Map<String, Any?>): Boolean {
        val subject = payload["sub"]
        val roles = payload[CLAIM_ROLES]
        return SignedTokenChecks.hasWholeSecondTimes(payload) &&
            (subject == null || subject is String) &&
            (!payload.containsKey(CLAIM_ROLES) || (roles is List<*> && roles.all { it is String }))
    }

    private fun checkClaims(claims: JWTClaimsSet): IdentityVerification {
        SignedTokenChecks.registeredClaimsRefusal(claims, ISSUER, audience, clock.instant())
            ?.let { return refused(it) }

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
    }
}
