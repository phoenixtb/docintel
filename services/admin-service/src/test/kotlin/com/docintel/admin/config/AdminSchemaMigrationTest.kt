package com.docintel.admin.config

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.output.MigrateResult
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.core.env.Environment
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A database volume initialised the way compose initialises one: the image compose runs, the
 * real config/postgres init files (copied to src/test/resources/postgres-init and kept equal
 * by scripts/check-postgres-init-copies.sh), the docker profile's configuration and
 * the compose roles: DDL user docintel, runtime role docintel_admin.
 */
@Testcontainers
@SpringBootTest(classes = [TenantDataSourceConfig::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ImportAutoConfiguration(FlywayAutoConfiguration::class)
@ActiveProfiles("docker")
class AdminSchemaMigrationTest {

    @Autowired private lateinit var environment: Environment
    @Autowired private lateinit var context: ApplicationContext
    @Autowired private lateinit var migration: MigrateResult

    @Test
    fun `the docker profile keeps Boot's own Flyway off`() {
        assertEquals("false", environment.getProperty("spring.flyway.enabled"))
        assertTrue(context.getBeansOfType(Flyway::class.java).isEmpty())
    }

    @Test
    fun `a database initialised by init_sql is baselined at V6 and migrated to the latest version on start`() {
        val history = superuser().use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT version, type, success FROM admin.flyway_schema_history ORDER BY installed_rank").use { rs ->
                    generateSequence { if (rs.next()) Triple(rs.getString(1), rs.getString(2), rs.getBoolean(3)) else null }.toList()
                }
            }
        }

        assertEquals(Triple("6", "BASELINE", true), history.first())
        assertTrue(Triple("7", "SQL", true) in history)
        assertTrue(Triple("8", "SQL", true) in history)
        assertTrue(history.all { it.third })
        assertTrue(migration.migrationsExecuted >= 2)
    }

    @Test
    fun `migrating replays none of V1 to V6 into the admin schema`() {
        superuser().use { c ->
            for (table in listOf("documents", "chunks", "conversations", "messages", "query_log")) {
                c.prepareStatement("SELECT to_regclass(?)").use { s ->
                    s.setString(1, "admin.$table")
                    s.executeQuery().use { rs -> rs.next(); assertNull(rs.getString(1), "admin.$table") }
                }
            }
        }
    }

    @Test
    fun `a second start applies nothing`() {
        val again = AdminSchemaMigration.migrate(
            DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password),
        )

        assertEquals(0, again.migrationsExecuted)
    }

    @Test
    fun `a tenant can reserve only one organisation id`() {
        runtimeRole().use { c ->
            insert(c, "t-one", "org-one-a")

            val e = assertThrows<SQLException> { insert(c, "t-one", "org-one-b") }
            assertTrue("\"tenant_zitadel_orgs_pkey\"" in e.message!!)
        }
    }

    @Test
    fun `two tenants cannot reserve the same organisation id`() {
        runtimeRole().use { c ->
            insert(c, "t-two", "org-shared")

            val e = assertThrows<SQLException> { insert(c, "t-three", "org-shared") }
            assertTrue("\"tenant_zitadel_orgs_org_id_key\"" in e.message!!)
        }
    }

    @Test
    fun `the runtime role reads, inserts and retires reservations but cannot rewrite or delete them`() {
        runtimeRole().use { c ->
            insert(c, "t-four", "org-four")
            c.createStatement().use { s ->
                s.executeQuery("SELECT zitadel_org_id FROM admin.tenant_zitadel_orgs WHERE tenant_id = 't-four'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("org-four", rs.getString(1))
                }

                assertEquals(1, s.executeUpdate("UPDATE admin.tenant_zitadel_orgs SET deleted_at = NOW() WHERE tenant_id = 't-four'"))

                val rewrite = assertThrows<SQLException> {
                    s.executeUpdate("UPDATE admin.tenant_zitadel_orgs SET zitadel_org_id = 'other' WHERE tenant_id = 't-four'")
                }
                assertTrue("permission denied" in rewrite.message!!)
                val revive = assertThrows<SQLException> {
                    s.executeUpdate("DELETE FROM admin.tenant_zitadel_orgs WHERE tenant_id = 't-four'")
                }
                assertTrue("permission denied" in revive.message!!)
            }
        }
    }

    @Test
    fun `the runtime role can retire a tenant id that has no reservation in one statement`() {
        runtimeRole().use { c ->
            // TenantOrganisationRepository.retire: insert a tombstone or mark the existing row.
            val retire = """
                INSERT INTO admin.tenant_zitadel_orgs AS t (tenant_id, zitadel_org_id, deleted_at) VALUES (?, ?, NOW())
                ON CONFLICT (tenant_id) DO UPDATE SET deleted_at = COALESCE(t.deleted_at, EXCLUDED.deleted_at)
            """.trimIndent()
            insert(c, "t-five", "org-five")
            for ((tenant, org) in listOf("t-five" to "placeholder-a", "t-six" to "placeholder-b")) {
                c.prepareStatement(retire).use {
                    it.setString(1, tenant)
                    it.setString(2, org)
                    assertEquals(1, it.executeUpdate())
                }
            }
            c.createStatement().use { s ->
                s.executeQuery(
                    "SELECT tenant_id, zitadel_org_id FROM admin.tenant_zitadel_orgs " +
                        "WHERE tenant_id IN ('t-five', 't-six') AND deleted_at IS NOT NULL ORDER BY tenant_id",
                ).use { rs ->
                    assertTrue(rs.next()); assertEquals("org-five", rs.getString(2))
                    assertTrue(rs.next()); assertEquals("placeholder-b", rs.getString(2))
                }
            }
        }
    }

    @Test
    fun `a tenant's quota limits can be neither missing nor negative`() {
        superuser().use { c ->
            for ((column, value, constraint) in listOf(
                Triple("quota_documents", "-1", "tenants_quota_documents_check"),
                Triple("quota_queries_per_day", "-1", "tenants_quota_queries_per_day_check"),
                Triple("quota_documents", "NULL", "quota_documents"),
                Triple("quota_queries_per_day", "NULL", "quota_queries_per_day"),
            )) {
                val e = assertThrows<SQLException> {
                    c.createStatement().use { it.executeUpdate("INSERT INTO admin.tenants (id, name, $column) VALUES ('t-quota', 'Q', $value)") }
                }
                assertTrue(constraint in e.message!!, "$column = $value: ${e.message}")
            }
            c.createStatement().use {
                assertEquals(1, it.executeUpdate("INSERT INTO admin.tenants (id, name, quota_documents, quota_queries_per_day) VALUES ('t-quota', 'Q', 0, 0)"))
            }
        }
    }

    @Test
    fun `the legacy docintel_app role gets nothing on reservations`() {
        superuser().use { c ->
            for (privilege in listOf("SELECT", "INSERT", "UPDATE", "DELETE")) {
                c.prepareStatement("SELECT has_table_privilege('docintel_app', 'admin.tenant_zitadel_orgs', ?)").use { s ->
                    s.setString(1, privilege)
                    s.executeQuery().use { rs -> rs.next(); assertFalse(rs.getBoolean(1), privilege) }
                }
            }
        }
    }

    private fun insert(c: Connection, tenantId: String, orgId: String) {
        c.prepareStatement("INSERT INTO admin.tenant_zitadel_orgs (tenant_id, zitadel_org_id) VALUES (?, ?)").use {
            it.setString(1, tenantId)
            it.setString(2, orgId)
            it.executeUpdate()
        }
    }

    private fun superuser(): Connection = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    private fun runtimeRole(): Connection = DriverManager.getConnection(postgres.jdbcUrl, RUNTIME_ROLE, RUNTIME_PASSWORD)

    companion object {
        private const val RUNTIME_ROLE = "docintel_admin"
        private const val RUNTIME_PASSWORD = "admin-test-password"

        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> =
            PostgreSQLContainer(DockerImageName.parse("postgres:18.1-trixie"))
                .withDatabaseName("docintel")
                .withUsername("docintel")
                .withPassword("docintel-test-password")
                .withEnv(
                    mapOf(
                        "DOCINTEL_APP_DB_PASSWORD" to "app-test-password",
                        "DOCINTEL_ADMIN_DB_PASSWORD" to RUNTIME_PASSWORD,
                        "DOCINTEL_DOCUMENTS_DB_PASSWORD" to "documents-test-password",
                        "DOCINTEL_RAG_DB_PASSWORD" to "rag-test-password",
                    ),
                )
                // Every init file, as compose mounts all of config/postgres; initdb runs a .sh
                // file whether or not the copy kept its executable bit.
                .withCopyFileToContainer(
                    MountableFile.forClasspathResource("postgres-init/"),
                    "/docker-entrypoint-initdb.d/",
                )

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            // The compose shape: runtime credentials embedded in the URL, DDL user given apart.
            registry.add("spring.datasource.url") {
                "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)}" +
                    "/docintel?user=$RUNTIME_ROLE&password=$RUNTIME_PASSWORD"
            }
            registry.add("spring.datasource.username") { RUNTIME_ROLE }
            registry.add("spring.datasource.password") { RUNTIME_PASSWORD }
            registry.add("flyway.ddl.username") { postgres.username }
            registry.add("flyway.ddl.password") { postgres.password }
        }
    }
}
