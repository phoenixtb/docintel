package com.docintel.document.filter

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.text.ParseException
import java.time.Clock
import java.time.Duration
import java.util.Date

/** The token one backend sends another in `X-Internal-Service-Token` (docs/contracts/internal-auth.md). */
object ServiceToken {
    const val TOKEN_TYPE = "docintel-service+jwt"
    const val CLAIM_TENANT = "tenant"

    /** How long a token is valid after it is signed; a caller signs one per request. */
    val TTL: Duration = Duration.ofSeconds(60)
}

/** A backend whose service token verified: which one, and the tenant it acts for (blank when none). */
data class VerifiedService(val service: String, val tenantId: String)

/** Outcome of [ServiceTokenVerifier.verify]. */
sealed interface ServiceVerification {
    data class Verified(val caller: VerifiedService) : ServiceVerification

    /** [reason] is for the log; it never reaches the caller and never quotes the token. */
    data class Refused(val reason: String) : ServiceVerification
}

/**
 * Verifies another backend's service token for [audience] (this service and no other).
 *
 * [serviceKeys] is the whole trust decision: the backends this service accepts calls from and
 * their public keys. A token must be signed by a key of one of them and name that same backend
 * as its issuer, so a trusted backend cannot sign as another. An empty map refuses every token.
 */
class ServiceTokenVerifier(
    serviceKeys: Map<String, List<ECPublicKey>>,
    private val audience: String,
    private val clock: Clock,
) {
    init {
        require(audience.isNotBlank()) { "The service token audience must not be blank" }
    }

    private val verifiers = serviceKeys.mapValues { (_, keys) -> keys.map { ECDSAVerifier(it) } }

    fun verify(token: String): ServiceVerification {
        if (verifiers.isEmpty()) return refused("this service accepts no service callers")
        val jwt = when (val parsed = SignedTokenChecks.parse(token, ServiceToken.TOKEN_TYPE)) {
            is SignedTokenChecks.Parsed.Refused -> return refused(parsed.reason)
            is SignedTokenChecks.Parsed.Token -> parsed.jwt
        }
        val service = verifiers.entries.firstOrNull { SignedTokenChecks.signedByAny(jwt, it.value) }?.key
            ?: return refused("signature matches no configured key")

        val payload = jwt.payload.toJSONObject() ?: return refused("claims are not a JSON object")
        val tenant = payload[ServiceToken.CLAIM_TENANT]
        if (!SignedTokenChecks.hasWholeSecondTimes(payload) || (tenant != null && tenant !is String)) {
            return refused("a claim has the wrong type")
        }
        val claims = try {
            jwt.jwtClaimsSet
        } catch (e: ParseException) {
            return refused("a claim has the wrong type")
        }
        SignedTokenChecks.registeredClaimsRefusal(claims, service, audience, clock.instant())
            ?.let { return refused(it) }
        // A token without a tenant is authentic but unusable on a tenant route; the tenant
        // filter refuses it with its own code (TENANT_IDENTITY_MISSING).
        val tenantId = (tenant as String?)?.takeIf { it.isNotBlank() }.orEmpty()
        return ServiceVerification.Verified(VerifiedService(service, tenantId))
    }

    private fun refused(reason: String) = ServiceVerification.Refused(reason)
}

/**
 * Signs this service's calls to other backends: one token per request, naming this service
 * ([issuer]), the one backend it is for and the tenant the call acts for.
 */
class ServiceTokenSigner(
    private val issuer: String,
    privateKey: ECPrivateKey,
    private val clock: Clock,
) {
    private val signer = ECDSASigner(privateKey)
    private val header =
        JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(ServiceToken.TOKEN_TYPE)).build()

    fun sign(audience: String, tenantId: String): String {
        val issuedAt = clock.instant()
        val claims = JWTClaimsSet.Builder()
            .issuer(issuer)
            .audience(audience)
            .issueTime(Date.from(issuedAt))
            .expirationTime(Date.from(issuedAt.plus(ServiceToken.TTL)))
            .apply { if (tenantId.isNotBlank()) claim(ServiceToken.CLAIM_TENANT, tenantId) }
            .build()
        return SignedJWT(header, claims).apply { sign(signer) }.serialize()
    }
}
