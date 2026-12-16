package com.docintel.gateway.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * What the gateway accepts as a valid access token. Bound from `docintel.security.jwt.*`
 * (fed by ZITADEL_ISSUER_URI, ZITADEL_PROJECT_ID and ZITADEL_JWK_SET_URI).
 *
 * Every field is required: a blank issuer or audience would silently drop that check, so
 * binding fails and the gateway does not start.
 *
 * @property issuer exact `iss` value the IdP puts in its tokens (the public issuer URL, which
 *   differs from the in-network address the keys are fetched from).
 * @property audience value that must appear in the token's `aud` list: the Zitadel project id.
 * @property jwkSetUri where the signing keys are fetched; not derived from the issuer because
 *   the issuer URL is not reachable from inside the compose network.
 */
@ConfigurationProperties("docintel.security.jwt")
data class JwtProperties(
    val issuer: String = "",
    val audience: String = "",
    val jwkSetUri: String = "",
) {
    init {
        require(issuer.isNotBlank()) { "docintel.security.jwt.issuer must be set (ZITADEL_ISSUER_URI)" }
        require(audience.isNotBlank()) { "docintel.security.jwt.audience must be set (ZITADEL_PROJECT_ID)" }
        require(jwkSetUri.isNotBlank()) { "docintel.security.jwt.jwk-set-uri must be set (ZITADEL_JWK_SET_URI)" }
    }
}
