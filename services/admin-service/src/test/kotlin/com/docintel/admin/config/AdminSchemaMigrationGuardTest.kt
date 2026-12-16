package com.docintel.admin.config

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.DriverManager
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A database that init.sql never ran on: V1-V6 must not be replayed into it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminSchemaMigrationGuardTest {

    private val postgres = PostgreSQLContainer(DockerImageName.parse("postgres:18.1-trixie"))

    @BeforeAll
    fun start() = postgres.start()

    @AfterAll
    fun stop() = postgres.stop()

    @Test
    fun `refuses to migrate an admin schema that init_sql did not create`() {
        val e = assertThrows<IllegalStateException> {
            AdminSchemaMigration.migrate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        }

        assertTrue("init.sql" in e.message!!)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT to_regnamespace('admin')").use { rs -> rs.next(); assertNull(rs.getString(1)) }
            }
        }
    }
}
