package com.docintel.document.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.validation.annotation.Validated
import java.time.Duration

/** The document status stream (`docintel.status-stream.*`). Validated at startup. */
@Validated
@ConfigurationProperties(prefix = "docintel.status-stream")
data class StatusStreamProperties(
    /**
     * How long one connection is served before the service ends it. A connection is filtered by
     * the identity it was opened with, so this bounds how long a role or clearance that has
     * since changed keeps deciding what is sent; the client reconnects and is checked again.
     * Kept at the access-token lifetime.
     */
    val maxAge: Duration = Duration.ofMinutes(15),
) {
    init {
        require(maxAge >= Duration.ofSeconds(30)) { "docintel.status-stream.max-age must be at least 30 s" }
    }
}

@Configuration
@EnableConfigurationProperties(StatusStreamProperties::class)
class StatusStreamConfig
