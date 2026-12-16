package com.docintel.document.config

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.validation.annotation.Validated
import java.time.Duration

/**
 * How document-service watches over ingestion it has queued (`docintel.ingestion.*`).
 * Validated at startup.
 */
@Validated
@ConfigurationProperties(prefix = "docintel.ingestion")
data class IngestionProperties(
    /**
     * An unfinished document nobody has touched for this long is taken to be stuck and queued
     * again. Progress events restart the window, so it bounds the silence of a running
     * ingestion, not its length.
     */
    val staleAfter: Duration = Duration.ofMinutes(10),
    /** Times a document is queued before the sweeper fails it instead of queueing it again. */
    @field:Min(1) @field:Max(20)
    val maxAttempts: Int = 3,
    /** Stuck documents one sweep takes. */
    @field:Min(1) @field:Max(500)
    val sweepBatchSize: Int = 20,
) {
    init {
        require(staleAfter >= Duration.ofMinutes(1)) { "docintel.ingestion.stale-after must be at least 1 minute" }
    }
}

@Configuration
@EnableConfigurationProperties(IngestionProperties::class)
class IngestionConfig
