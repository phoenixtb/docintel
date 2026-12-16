package com.docintel.admin.repository

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Runs the real V7 migration file (the Spring tests use schema.sql instead of Flyway) and checks
 * the constraints the organisation-id reservation relies on, and the runtime role's privileges.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TenantZitadelOrgsMigrationTest {

    private val postgres = PostgreSQLContainer(DockerImageName.parse("postgres:15-alpine"))
    private lateinit var connection: Connection

    @BeforeAll
    fun migrate() {
        postgres.start()
        connection = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)
        val migration = javaClass.getResource("/db/migration/V7__tenant_zitadel_orgs.sql")!!.readText()
        connection.createStatement().use {
            it.execute("CREATE ROLE docintel_admin")
            it.execute("CREATE SCHEMA admin")
            it.execute(migration)
        }
    }

    @AfterAll
    fun stop() {
        connection.close()
        postgres.stop()
    }

    @Test
    fun `a tenant can reserve only one organisation id`() {
        insert("t-one", "org-one-a")

        val e = assertThrows<SQLException> { insert("t-one", "org-one-b") }
        assertTrue("\"tenant_zitadel_orgs_pkey\"" in e.message!!)
    }

    @Test
    fun `two tenants cannot reserve the same organisation id`() {
        insert("t-two", "org-shared")

        val e = assertThrows<SQLException> { insert("t-three", "org-shared") }
        assertTrue("\"tenant_zitadel_orgs_org_id_key\"" in e.message!!)
    }

    @Test
    fun `the runtime role may read, insert and delete reservations but not rewrite them`() {
        assertTrue(privilege("SELECT"))
        assertTrue(privilege("INSERT"))
        assertTrue(privilege("DELETE"))
        assertFalse(privilege("UPDATE"))
    }

    private fun insert(tenantId: String, orgId: String) {
        connection.prepareStatement("INSERT INTO admin.tenant_zitadel_orgs (tenant_id, zitadel_org_id) VALUES (?, ?)").use {
            it.setString(1, tenantId)
            it.setString(2, orgId)
            it.executeUpdate()
        }
    }

    private fun privilege(name: String): Boolean =
        connection.prepareStatement("SELECT has_table_privilege('docintel_admin', 'admin.tenant_zitadel_orgs', ?)").use {
            it.setString(1, name)
            it.executeQuery().use { rs -> rs.next(); rs.getBoolean(1) }
        }
}
