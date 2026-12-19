package com.docintel.gateway.config

import io.netty.channel.ChannelOption
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2ErrorCodes
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtClaimNames
import org.springframework.security.oauth2.jwt.JwtClaimValidator
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.jwt.JwtIssuerValidator
import org.springframework.security.oauth2.jwt.JwtTimestampValidator
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.web.reactive.function.client.WebClient
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The one JWT decoder of the gateway: signature against the IdP's JWKS, then `exp` (required),
 * `nbf`, `iss` and `aud`, behind a verification cache ([CachingReactiveJwtDecoder]).
 *
 * `NimbusReactiveJwtDecoder.withJwkSetUri(...).build()` alone checks timestamps only, and only
 * when present; Boot's `issuer-uri`/`audiences` properties apply only to the decoder Boot
 * creates itself, which a custom bean replaces. The validators are therefore set here explicitly.
 *
 * When the JWKS cannot be fetched, Nimbus raises an `IllegalStateException` that Spring Security
 * passes through as a 500. It is turned into [KeySetUnavailableException] here, so that
 * `SecurityConfig` can answer 503 instead; a token that is malformed or fails a check remains a
 * `BadJwtException`, answered 401.
 */
@Configuration
@EnableConfigurationProperties(JwtProperties::class)
class JwtDecoderConfig {

    @Bean
    fun jwtDecoder(properties: JwtProperties, clock: Clock, addresses: BackendAddresses): ReactiveJwtDecoder {
        // The key set is fetched from the IdP by name, with a bounded wait like every outbound call.
        val keySetClient = WebClient.builder()
            .clientConnector(
                ReactorClientHttpConnector(
                    addresses.client()
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, KEY_SET_CONNECT_TIMEOUT.toMillis().toInt())
                        .responseTimeout(KEY_SET_RESPONSE_TIMEOUT)
                )
            )
            .build()
        val nimbus = NimbusReactiveJwtDecoder.withJwkSetUri(properties.jwkSetUri).webClient(keySetClient).build()
        nimbus.setJwtValidator(validator(properties, clock))
        val verifying = ReactiveJwtDecoder { token ->
            nimbus.decode(token).onErrorMap(IllegalStateException::class.java) { KeySetUnavailableException(it) }
        }
        return CachingReactiveJwtDecoder(verifying, clock)
    }

    private companion object {
        val KEY_SET_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(2)
        val KEY_SET_RESPONSE_TIMEOUT: Duration = Duration.ofSeconds(5)
    }

    private fun validator(properties: JwtProperties, clock: Clock): OAuth2TokenValidator<Jwt> =
        JwtValidators.createDefaultWithValidators(
            JwtClaimValidator<Instant?>(JwtClaimNames.EXP) { it != null },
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

/**
 * The IdP's signing keys could not be fetched, so the token could not be checked either way.
 * Deliberately not a `BadJwtException`: it says nothing about the token.
 */
class KeySetUnavailableException(cause: Throwable) :
    JwtException("The identity provider's signing keys could not be fetched", cause)
