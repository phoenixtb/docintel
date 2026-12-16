package com.docintel.admin.config

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.output.MigrateResult
import org.slf4j.LoggerFactory
import javax.sql.DataSource

/**
 * Brings the admin schema to the latest migration in `db/migration`.
 *
 * `config/postgres/init.sql` creates the admin schema as it stands after V6 when a database
 * volume is initialised, and existing volumes carry that schema with no Flyway history. V1–V6
 * cannot be replayed over it: they predate the per-service schemas, and V1's unqualified
 * `CREATE TABLE IF NOT EXISTS documents/chunks/conversations/messages` would create those tables
 * inside `admin`. Flyway therefore records a baseline at V6 on a schema that has tables but no
 * history and applies V7 onwards; a schema with history just continues.
 *
 * An admin schema with neither history nor `admin.tenants` was not initialised by init.sql.
 * Migrating it would replay V1–V6 into the pre-separation layout, so startup stops instead.
 */
object AdminSchemaMigration {

    /** The version init.sql's admin schema corresponds to; Flyway applies the versions after it. */
    const val BASELINE_VERSION = "6"

    private const val SCHEMA = "admin"

    private val log = LoggerFactory.getLogger(AdminSchemaMigration::class.java)

    fun migrate(dataSource: DataSource): MigrateResult {
        requireInitialisedSchema(dataSource)
        val result = Flyway.configure()
            .dataSource(dataSource)
            .schemas(SCHEMA)
            .defaultSchema(SCHEMA)
            .locations("classpath:db/migration")
            .baselineOnMigrate(true)
            .baselineVersion(BASELINE_VERSION)
            .load()
            .migrate()
        log.info(
            "Schema {} is at version {}; {} migration(s) applied on this start",
            SCHEMA, result.targetSchemaVersion ?: result.initialSchemaVersion, result.migrationsExecuted,
        )
        return result
    }

    private fun requireInitialisedSchema(dataSource: DataSource) {
        val (hasHistory, hasTenants) = dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT to_regclass('$SCHEMA.flyway_schema_history') IS NOT NULL, " +
                        "to_regclass('$SCHEMA.tenants') IS NOT NULL",
                ).use { rs ->
                    rs.next()
                    rs.getBoolean(1) to rs.getBoolean(2)
                }
            }
        }
        check(hasHistory || hasTenants) {
            "Schema $SCHEMA has neither Flyway history nor a tenants table: the database was not " +
                "initialised with config/postgres/00-roles.sh and init.sql, which create the admin " +
                "schema at version $BASELINE_VERSION. Refusing to replay V1-V$BASELINE_VERSION."
        }
    }
}
