package com.docintel.admin.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

/**
 * How tenant quota limits are published to the shared Redis (`docintel.quotas.*`), where the
 * gateway and document-service read them (docs/contracts/quotas.md). Checked at startup.
 *
 * Every limit is written with [limitTtl] and rewritten every [publishInterval], so a Redis that
 * lost its data has the limits back within one interval, and a deleted tenant's limits expire
 * by themselves. The TTL is at least two intervals: one failed sweep loses no limit.
 */
@ConfigurationProperties(prefix = "docintel.quotas")
data class QuotaProperties(
    val publishInterval: Duration = Duration.ofMinutes(5),
    val limitTtl: Duration = Duration.ofMinutes(15),
) {
    init {
        require(!publishInterval.isNegative && !publishInterval.isZero) {
            "docintel.quotas.publish-interval must be positive, was $publishInterval"
        }
        require(limitTtl >= publishInterval.multipliedBy(2)) {
            "docintel.quotas.limit-ttl ($limitTtl) must be at least twice docintel.quotas.publish-interval ($publishInterval)"
        }
    }
}

@Configuration
@EnableConfigurationProperties(QuotaProperties::class)
class QuotaConfig
