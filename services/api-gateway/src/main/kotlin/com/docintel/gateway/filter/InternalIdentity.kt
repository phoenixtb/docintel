package com.docintel.gateway.filter

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.security.interfaces.ECPrivateKey
import java.time.Clock
import java.time.Duration
import java.util.Date

/**
 * Who a forwarded request acts for, as the gateway established it from the validated access
 * token. Everything a backend may base a decision on is here, so everything is signed.
 */
data class InternalIdentity(
    val requestId: String,
    val tenantId: String,
    val userId: String?,
    val role: String,
    val roles: List<String>,
    val clearance: String,
    val email: String?,
    val name: String?,
)

/**
 * Signs an [InternalIdentity] for one backend (docs/contracts/internal-auth.md).
 *
 * A compact JWS, ES256. `aud` names the one backend the token is for, so a token captured on
 * the way to one service is refused by every other; `exp` is [ttl] after `iat`.
 */
class InternalIdentitySigner(
    signingKey: ECPrivateKey,
    private val ttl: Duration,
    private val clock: Clock,
) {
    private val signer = ECDSASigner(signingKey)
    private val header = JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(TOKEN_TYPE)).build()

    fun sign(identity: InternalIdentity, audience: String): String {
        val now = clock.instant()
        val claims = JWTClaimsSet.Builder()
            .issuer(ISSUER)
            .audience(audience)
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plus(ttl)))
            .claim(CLAIM_REQUEST_ID, identity.requestId)
            .claim(CLAIM_TENANT, identity.tenantId)
            .claim(CLAIM_ROLE, identity.role)
            .claim(CLAIM_ROLES, identity.roles)
            .claim(CLAIM_CLEARANCE, identity.clearance)
        identity.userId?.let { claims.subject(it) }
        identity.email?.let { claims.claim(CLAIM_EMAIL, it) }
        identity.name?.let { claims.claim(CLAIM_NAME, it) }
        return SignedJWT(header, claims.build()).apply { sign(signer) }.serialize()
    }

    companion object {
        const val ISSUER = "docintel-gateway"
        const val TOKEN_TYPE = "docintel-identity+jwt"
        const val CLAIM_REQUEST_ID = "rid"
        const val CLAIM_TENANT = "tenant"
        const val CLAIM_ROLE = "role"
        const val CLAIM_ROLES = "roles"
        const val CLAIM_CLEARANCE = "clearance"
        const val CLAIM_EMAIL = "email"
        const val CLAIM_NAME = "name"
    }
}
