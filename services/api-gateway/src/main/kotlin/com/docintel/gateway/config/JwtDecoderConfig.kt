package com.docintel.gateway.config

import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2ErrorCodes
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtIssuerValidator
import org.springframework.security.oauth2.jwt.JwtTimestampValidator
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import java.time.Clock

/**
 * The one JWT decoder of the gateway: signature against the IdP's JWKS, then `exp`/`nbf`,
 * `iss` and `aud`, behind a verification cache ([CachingReactiveJwtDecoder]).
 *
 * `NimbusReactiveJwtDecoder.withJwkSetUri(...).build()` alone checks timestamps only, and Boot's
 * `issuer-uri`/`audiences` properties apply only to the decoder Boot creates itself, which a
 * custom bean replaces. The validators are therefore set here explicitly.
 */
@Configuration
@EnableConfigurationProperties(JwtProperties::class)
class JwtDecoderConfig {

    @Bean
    fun jwtDecoder(properties: JwtProperties, clock: Clock): ReactiveJwtDecoder {
        val nimbus = NimbusReactiveJwtDecoder.withJwkSetUri(properties.jwkSetUri).build()
        nimbus.setJwtValidator(validator(properties, clock))
        return CachingReactiveJwtDecoder(nimbus, clock)
    }

    private fun validator(properties: JwtProperties, clock: Clock): OAuth2TokenValidator<Jwt> =
        JwtValidators.createDefaultWithValidators(
            JwtTimestampValidator().apply { setClock(clock) },
            JwtIssuerValidator(properties.issuer),
            AudienceValidator(properties.audience),
        )

    /** Requires [audience] among the token's `aud` values; a token without `aud` fails. */
    private class AudienceValidator(private val audience: String) : OAuth2TokenValidator<Jwt> {
        override fun validate(token: Jwt): OAuth2TokenValidatorResult =
            if (token.audience?.contains(audience) == true) {
                OAuth2TokenValidatorResult.success()
            } else {
                OAuth2TokenValidatorResult.failure(
                    OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "The required audience is missing", null)
                )
            }
    }
}
