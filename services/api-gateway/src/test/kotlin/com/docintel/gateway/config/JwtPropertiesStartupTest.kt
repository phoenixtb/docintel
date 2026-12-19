package com.docintel.gateway.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import java.time.Duration

/**
 * A blank issuer or audience would turn its check off; the gateway must refuse to start
 * instead. Loads the real decoder configuration with the given properties.
 */
class JwtPropertiesStartupTest {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(ClockConfig::class.java, JwtDecoderConfig::class.java)
        .withBean(BackendAddresses::class.java, { BackendAddresses(Duration.ofSeconds(5)) })

    private fun properties(issuer: String, audience: String, jwkSetUri: String) = arrayOf(
        "docintel.security.jwt.issuer=$issuer",
        "docintel.security.jwt.audience=$audience",
        "docintel.security.jwt.jwk-set-uri=$jwkSetUri",
    )

    @Test
    fun `starts with an issuer, an audience and a key set`() {
        runner.withPropertyValues(*properties("http://idp.test", "project-1", "http://idp.test/keys"))
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).hasSingleBean(ReactiveJwtDecoder::class.java)
            }
    }

    @ParameterizedTest(name = "{4}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
            ''              | project-1 | http://idp.test/keys | issuer          | blank issuer
            '   '           | project-1 | http://idp.test/keys | issuer          | whitespace issuer
            http://idp.test | ''        | http://idp.test/keys | audience        | blank audience
            http://idp.test | '  '      | http://idp.test/keys | audience        | whitespace audience
            http://idp.test | project-1 | ''                   | jwk-set-uri     | blank key set""",
    )
    fun `fails to start when a JWT check is not configured`(
        issuer: String,
        audience: String,
        jwkSetUri: String,
        missing: String,
        @Suppress("UNUSED_PARAMETER") case: String,
    ) {
        runner.withPropertyValues(*properties(issuer, audience, jwkSetUri))
            .run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessageContaining("docintel.security.jwt.$missing")
            }
    }

    @Test
    fun `fails to start when the JWT properties are absent`() {
        runner.run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).rootCause().hasMessageContaining("docintel.security.jwt.issuer")
        }
    }
}
