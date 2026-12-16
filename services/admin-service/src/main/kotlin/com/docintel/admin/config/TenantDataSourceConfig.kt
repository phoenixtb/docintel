package com.docintel.admin.config

import com.docintel.admin.tenant.TenantAwareDataSource
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.api.output.MigrateResult
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.DependsOn
import org.springframework.context.annotation.Primary
import javax.sql.DataSource

@Configuration
class TenantDataSourceConfig(
    @Value("\${spring.datasource.url}") private val url: String,
    @Value("\${spring.datasource.username}") private val username: String,
    @Value("\${spring.datasource.password}") private val password: String,
    // DDL user has schema-level CREATE privilege needed for Flyway history table.
    // Falls back to the runtime user if not set (local dev without RLS).
    @Value("\${flyway.ddl.username:\${spring.datasource.username}}") private val flywayUsername: String,
    @Value("\${flyway.ddl.password:\${spring.datasource.password}}") private val flywayPassword: String,
) {

    @Bean("hikariDataSource")
    @DependsOn("adminSchemaMigration")
    fun hikariDataSource(): HikariDataSource {
        // Capture outer-class fields into locals before entering the apply block.
        // Inside HikariConfig.apply { }, unqualified 'username'/'password' would
        // resolve to HikariConfig's own (null) getter rather than TenantDataSourceConfig's
        // constructor parameters — causing SCRAM auth failures when the URL has no
        // embedded credentials (e.g. test containers).
        val dsUrl      = url
        val dsUsername = username
        val dsPassword = password
        return HikariDataSource(HikariConfig().apply {
            jdbcUrl           = dsUrl
            this.username     = dsUsername
            this.password     = dsPassword
            maximumPoolSize   = 10
            minimumIdle       = 2
            connectionTimeout = 30_000
            idleTimeout       = 600_000
            maxLifetime       = 1_800_000
            // Ensure every connection resolves unqualified names in the right schemas.
            // Production roles have this set via ALTER ROLE; this covers test roles too.
            connectionInitSql = "SET search_path = admin, documents, conversations, public"
        })
    }

    @Bean
    @Primary
    fun dataSource(hikariDataSource: HikariDataSource): DataSource =
        TenantAwareDataSource(hikariDataSource)

    /**
     * Migrates the admin schema (see [AdminSchemaMigration]) before any other bean can reach the
     * database: [hikariDataSource] depends on this bean. It runs in every profile;
     * `spring.flyway.enabled` stays false only to keep Boot's auto-configured Flyway, which would
     * use the runtime role and the public schema, out of the way.
     *
     * Flyway connects as the DDL user (schema owner), not the runtime role, and bypasses
     * TenantAwareDataSource so row-level security plays no part in DDL. The JDBC URL may embed
     * user/password query parameters (e.g. ?user=docintel_admin), which the PostgreSQL driver
     * prefers over HikariCP's username/password, so they are stripped. The pool is closed once
     * the migration is done rather than holding DDL-user connections for the life of the service.
     */
    @Bean
    fun adminSchemaMigration(): MigrateResult {
        val baseUrl = url
            .replace(Regex("[?&]user=[^&]*"), "")
            .replace(Regex("[?&]password=[^&]*"), "")
            .replace(Regex("\\?$"), "")  // clean trailing '?' if all params stripped

        val fwUsername = flywayUsername
        val fwPassword = flywayPassword
        return HikariDataSource(HikariConfig().apply {
            jdbcUrl           = baseUrl
            this.username     = fwUsername
            this.password     = fwPassword
            maximumPoolSize   = 2
            connectionTimeout = 30_000
            connectionInitSql = "SET search_path = admin, documents, conversations, public"
        }).use { AdminSchemaMigration.migrate(it) }
    }
}
