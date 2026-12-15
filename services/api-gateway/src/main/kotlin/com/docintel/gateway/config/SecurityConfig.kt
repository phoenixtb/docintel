package com.docintel.gateway.config

import com.docintel.gateway.error.writeErrorEnvelope
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.web.context.WebServerApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity
import org.springframework.security.config.web.server.ServerHttpSecurity
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.ServerAuthenticationEntryPoint
import org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.reactive.CorsConfigurationSource
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource

/**
 * The gateway's single security chain, the same in every profile:
 * - application port: every request needs a valid bearer JWT except the gateway's own
 *   `/health` and its OpenAPI document; actuator is not served there;
 * - management port (`management.server.port`, not published by compose): actuator endpoints
 *   are open, anything else is denied.
 *
 * Both 401 paths, no token (exception handling) and a token the decoder refuses (resource
 * server), answer with the gateway's error envelope.
 */
@Configuration
@EnableWebFluxSecurity
class SecurityConfig {

    @Bean
    fun securityWebFilterChain(
        http: ServerHttpSecurity,
        corsSource: CorsConfigurationSource,
        jwtDecoder: ReactiveJwtDecoder,
    ): SecurityWebFilterChain {
        val unauthorized = ServerAuthenticationEntryPoint { exchange, _ ->
            writeErrorEnvelope(
                exchange, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing or invalid access token."
            )
        }
        return http
            .csrf { it.disable() }
            .cors { it.configurationSource(corsSource) }
            .exceptionHandling { handling ->
                handling
                    .authenticationEntryPoint(unauthorized)
                    .accessDeniedHandler { exchange, _ ->
                        writeErrorEnvelope(
                            exchange, HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied."
                        )
                    }
            }
            .oauth2ResourceServer { oauth2 ->
                oauth2
                    .authenticationEntryPoint(unauthorized)
                    .jwt { it.jwtDecoder(jwtDecoder) }
            }
            .authorizeExchange { auth ->
                auth
                    .matchers(AndServerWebExchangeMatcher(MANAGEMENT_SERVER, ACTUATOR_PATHS)).permitAll()
                    .matchers(MANAGEMENT_SERVER).denyAll()
                    .pathMatchers("/health", "/openapi.json").permitAll()
                    .anyExchange().authenticated()
            }
            .build()
    }

    private companion object {
        val ACTUATOR_PATHS = PathPatternParserServerWebExchangeMatcher("/actuator/**")

        /**
         * A request that arrived on the management port. In WebFlux the management server's
         * handler also sees the parent context's handler mappings and this filter chain, so
         * without this rule it would proxy API routes too.
         */
        val MANAGEMENT_SERVER = ServerWebExchangeMatcher { exchange ->
            val context = exchange.applicationContext
            if (context != null && WebServerApplicationContext.hasServerNamespace(context, "management")) {
                ServerWebExchangeMatcher.MatchResult.match()
            } else {
                ServerWebExchangeMatcher.MatchResult.notMatch()
            }
        }
    }

    @Bean
    fun corsConfigurationSource(
        @Value("\${docintel.cors.allowed-origins:http://localhost:3001}") allowedOriginsRaw: String
    ): CorsConfigurationSource {
        val origins = allowedOriginsRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val configuration = CorsConfiguration().apply {
            allowedOrigins = origins
            allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            allowedHeaders = listOf("*")
            exposedHeaders = listOf(
                "X-Tenant-Id", "X-Request-Id",
                "X-RateLimit-Limit", "X-RateLimit-Remaining", "Retry-After"
            )
            allowCredentials = true
            maxAge = 3600L
        }
        return UrlBasedCorsConfigurationSource().apply {
            registerCorsConfiguration("/**", configuration)
        }
    }
}
