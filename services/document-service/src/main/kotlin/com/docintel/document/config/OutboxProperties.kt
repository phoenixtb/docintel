package com.docintel.document.config

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.validation.annotation.Validated
import java.time.Duration

/** How the outbox relay works (`docintel.outbox.*`). Validated at startup. */
@Validated
@ConfigurationProperties(prefix = "docintel.outbox")
data class OutboxProperties(
    /**
     * How often the relay looks for events nobody woke it for: after a restart, a failed
     * publish, or a commit whose wake-up was lost. A fresh event does not wait for it.
     */
    val pollInterval: Duration = Duration.ofSeconds(2),
    /** Events one claim takes. */
    @field:Min(1) @field:Max(500)
    val batchSize: Int = 50,
    /**
     * How long claimed events are kept from other relays. A pass ends at its first failed
     * publish, so it lasts at most one Redis command timeout plus a batch of successful
     * publishes; the lease must stay well above that.
     */
    val lease: Duration = Duration.ofMinutes(1),
) {
    init {
        require(pollInterval >= Duration.ofMillis(100)) { "docintel.outbox.poll-interval must be at least 100 ms" }
        require(lease >= Duration.ofSeconds(10)) { "docintel.outbox.lease must be at least 10 s" }
    }
}

@Configuration
@EnableConfigurationProperties(OutboxProperties::class)
class OutboxConfig
