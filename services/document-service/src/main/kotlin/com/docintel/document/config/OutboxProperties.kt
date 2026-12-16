package com.docintel.document.config

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.validation.annotation.Validated
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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
class OutboxConfig {

    /**
     * Runs the relay pass a commit asks for. One thread of its own: a publish that waits for
     * Redis never takes a thread from the scheduled jobs, and passes cannot pile up in parallel.
     */
    @Bean(destroyMethod = "shutdown")
    fun outboxWakeUpExecutor(): ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "outbox-wake-up").apply { isDaemon = true }
    }
}
