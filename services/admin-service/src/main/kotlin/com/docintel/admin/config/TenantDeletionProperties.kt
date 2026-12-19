package com.docintel.admin.config

import com.docintel.admin.domain.TenantDeletionPolicy
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import java.time.Duration
import java.util.concurrent.ThreadLocalRandom

/**
 * How tenant deletions are worked through (`docintel.tenant-deletion.*`). Checked at startup.
 *
 * [quietPeriod] must be longer than the lifetime of an access token: it is how long the first
 * removal waits after the tenant's organisation is deactivated, so that no token issued
 * before can write behind a finished step.
 */
@ConfigurationProperties(prefix = "docintel.tenant-deletion")
data class TenantDeletionProperties(
    /** False keeps the schedule off; deletions are then recorded and not worked on. */
    val enabled: Boolean = true,
    /** How often due tasks are looked for, and how soon an unfinished step is looked at again. */
    val pollInterval: Duration = Duration.ofSeconds(15),
    val quietPeriod: Duration = Duration.ofMinutes(16),
    /** How long a claimed step is kept from other workers; above what one step can take. */
    val lease: Duration = Duration.ofMinutes(10),
    val firstBackoff: Duration = Duration.ofSeconds(30),
    val maxBackoff: Duration = Duration.ofMinutes(15),
) {
    init {
        listOf(
            "poll-interval" to pollInterval, "quiet-period" to quietPeriod, "lease" to lease,
            "first-backoff" to firstBackoff, "max-backoff" to maxBackoff,
        ).forEach { (name, value) ->
            require(!value.isNegative && !value.isZero) { "docintel.tenant-deletion.$name must be positive, was $value" }
        }
        require(maxBackoff >= firstBackoff) { "docintel.tenant-deletion.max-backoff must not be below first-backoff" }
    }
}

/** A number in [0, 1) that spreads retries; a bean so that tests can fix it. */
fun interface Jitter {
    fun next(): Double
}

@Configuration
@EnableScheduling
@EnableConfigurationProperties(TenantDeletionProperties::class)
class TenantDeletionConfig {

    @Bean
    fun tenantDeletionPolicy(properties: TenantDeletionProperties) = TenantDeletionPolicy(
        quietPeriod = properties.quietPeriod,
        pollInterval = properties.pollInterval,
        firstBackoff = properties.firstBackoff,
        maxBackoff = properties.maxBackoff,
    )

    @Bean
    fun jitter() = Jitter { ThreadLocalRandom.current().nextDouble() }
}
