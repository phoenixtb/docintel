package com.docintel.admin

import com.docintel.admin.support.TestIdentity
import com.docintel.admin.support.TestServices
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName

/**
 * Base class for integration tests that require a real PostgreSQL database and Redis.
 * Uses Testcontainers to spin up temporary containers for each test run.
 * Docker must be running.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
abstract class BaseIntegrationTest {

    companion object {
        @Container
        @JvmStatic
        val postgresContainer: PostgreSQLContainer<*> =
            PostgreSQLContainer(DockerImageName.parse("postgres:15-alpine"))
                .withDatabaseName("testdb")
                .withUsername("test")
                .withPassword("test")
                .withInitScript("schema.sql")

        /** The shared Redis, where tenants' quota limits are published (QuotaLimitPublisher). */
        @Container
        @JvmStatic
        val redisContainer: GenericContainer<*> =
            GenericContainer(DockerImageName.parse("redis:7.4.0-alpine")).withExposedPorts(6379)

        @DynamicPropertySource
        @JvmStatic
        fun configureProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url")              { postgresContainer.jdbcUrl }
            registry.add("spring.datasource.username")         { postgresContainer.username }
            registry.add("spring.datasource.password")         { postgresContainer.password }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.data.redis.host")             { redisContainer.host }
            registry.add("spring.data.redis.port")             { redisContainer.getMappedPort(6379) }
            registry.add("flyway.ddl.username")                { postgresContainer.username }
            registry.add("flyway.ddl.password")                { postgresContainer.password }
            // The gateway's public key: tests sign identity tokens with TestIdentity.gatewayKey.
            registry.add("internal.identity.public-keys")      { TestIdentity.publicKeysProperty() }
            // As deployed: no backend calls admin-service, so it trusts none and only signs.
            registry.add("internal.service.public-keys")       { "" }
            registry.add("internal.service.private-key")       { TestServices.privateKeyProperty() }
        }
    }
}
