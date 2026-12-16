package com.docintel.document.config

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Turns the `@Scheduled` jobs on (sweepers, deletion worker, outbox poll, heartbeats).
 *
 * `docintel.scheduling.enabled=false` turns them off. The test profile does: Spring caches
 * several application contexts during a test run, all on one database, and a timer in one
 * context would work on rows a test in another has just written. Tests call the jobs they are
 * about. Not a production setting: without the jobs nothing is swept, deleted or re-published.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "docintel.scheduling", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class SchedulingConfig
