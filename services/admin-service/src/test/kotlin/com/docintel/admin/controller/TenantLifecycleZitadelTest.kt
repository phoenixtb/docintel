package com.docintel.admin.controller

import com.docintel.admin.BaseIntegrationTest
import com.docintel.admin.dto.ClearCacheResponse
import com.docintel.admin.service.AnalyticsServiceClient
import com.docintel.admin.service.CacheService
import com.docintel.admin.service.DocumentServiceClient
import com.docintel.admin.service.ModelProfileService
import com.docintel.admin.service.ProvisioningService
import com.docintel.admin.service.QuotaLimitPublisher
import com.docintel.admin.service.RagServiceClient
import com.docintel.admin.service.ZitadelService.Companion.GRANT_ACTIVE
import com.docintel.admin.config.Jitter
import com.docintel.admin.repository.TenantDeletionTask
import com.docintel.admin.repository.TenantDeletionTaskRepository
import com.docintel.admin.scheduler.TenantDeletionWorker
import com.docintel.admin.support.MutableClock
import com.docintel.admin.support.MutableClockConfig
import com.docintel.admin.support.TestIdentity
import com.docintel.admin.support.asGatewayUser
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.github.tomakehurst.wiremock.stubbing.Scenario
import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import io.mockk.just
import io.mockk.runs
import io.mockk.verify
import io.mockk.verifyOrder
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.web.client.HttpServerErrorException
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PROJECT = "project-1"
// The defaults of TenantDeletionProperties.
private val QUIET_PERIOD: Duration = Duration.ofMinutes(16)
private val POLL_INTERVAL: Duration = Duration.ofSeconds(15)
private val LEASE: Duration = Duration.ofMinutes(10)
private val MAX_BACKOFF: Duration = Duration.ofMinutes(15)
private const val GAMMA_ORG = "org-gamma"
private const val PLATFORM_ORG = "org-platform"
private const val FOREIGN_ORG = "org-someone-else"
private const val ACTIVE = "ORGANIZATION_STATE_ACTIVE"
private const val INACTIVE = "ORGANIZATION_STATE_INACTIVE"

/**
 * Tenant creation, deletion and user listing against a stub Zitadel at the HTTP boundary (real
 * ZitadelService and WebClient, WireMock answering in the shapes of the Zitadel v4 API). The
 * other services the lifecycle calls are mocks; the tenant row and the organisation-id
 * reservation are real Postgres.
 *
 * The rules under test: when Zitadel fails, the API answers 502 IDENTITY_PROVIDER_ERROR, never
 * success and never an empty or guessed answer; an organisation admin-service did not create
 * is never adopted or granted the project; a non-tenant organisation is never deactivated.
 */
@AutoConfigureMockMvc
@Import(MutableClockConfig::class)
class TenantLifecycleZitadelTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var jdbcTemplate: JdbcTemplate
    @Autowired private lateinit var worker: TenantDeletionWorker
    @Autowired private lateinit var deletionTasks: TenantDeletionTaskRepository
    @Autowired private lateinit var clock: MutableClock

    @Autowired private lateinit var redis: StringRedisTemplate
    @MockkBean private lateinit var provisioningService: ProvisioningService
    @MockkBean private lateinit var modelProfileService: ModelProfileService
    @MockkBean private lateinit var cacheService: CacheService
    @MockkBean private lateinit var documentServiceClient: DocumentServiceClient
    @MockkBean private lateinit var ragServiceClient: RagServiceClient
    @MockkBean private lateinit var analyticsServiceClient: AnalyticsServiceClient
    // No jitter: the tests assert the exact time of the next attempt.
    @MockkBean private lateinit var jitter: Jitter

    companion object {
        private val zitadel = WireMockServer(WireMockConfiguration.options().dynamicPort()).apply { start() }

        @JvmStatic
        @DynamicPropertySource
        fun zitadelProperties(registry: DynamicPropertyRegistry) {
            registry.add("zitadel.url") { "http://localhost:${zitadel.port()}" }
            registry.add("zitadel.pat") { "writer-pat" }
            registry.add("zitadel.project-id") { PROJECT }
            registry.add("zitadel.timeout") { "300ms" }
        }

        @JvmStatic
        @AfterAll
        fun stopZitadel() = zitadel.stop()
    }

    @BeforeEach
    fun setUp() {
        zitadel.resetAll()
        jdbcTemplate.execute("DELETE FROM admin.users")
        jdbcTemplate.execute("DELETE FROM admin.user_preferences")
        jdbcTemplate.execute("DELETE FROM admin.tenants")
        jdbcTemplate.execute("DELETE FROM admin.tenant_zitadel_orgs")
        jdbcTemplate.execute("DELETE FROM admin.tenant_deletion_tasks")
        clock.reset()

        every { jitter.next() } returns 0.0
        every { provisioningService.createTenantBucket(any()) } just runs
        every { provisioningService.deleteQdrantCollection(any()) } just runs
        every { provisioningService.purgeTenantBucket(any()) } returns 0
        every { modelProfileService.seedTenantProfiles(any()) } returns emptyList()
        every { cacheService.clearTenantCache(any()) } answers { ClearCacheResponse(true, 0, firstArg()) }
        every { cacheService.removeTenantEntries(any()) } just runs
        every { documentServiceClient.purgeTenant(any()) } returns 0L
        every { ragServiceClient.deleteAllConversations(any()) } just runs
        every { analyticsServiceClient.deleteTenantData(any()) } just runs
    }

    // ---- Tenant creation ---------------------------------------------------------------------

    @Test
    fun `creating a tenant reserves an organisation id, creates the organisation with it and grants it the project`() {
        stubOrgSearch("[]")
        stubOrgCreationEchoingTheRequestedId()
        stubGrantedProjects("[]", orgId = null)
        stubProjectGrant(okJson("""{"grantId": "pg-1"}"""))

        createGamma().andExpect(status().isOk)

        val reserved = assertNotNull(reservedOrgId("gamma"))
        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/v2/organizations"))
                .withHeader("Authorization", equalTo("Bearer writer-pat"))
                .withRequestBody(equalToJson("""{"name": "gamma", "organizationId": "$reserved"}"""))
        )
        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants"))
                .withRequestBody(equalToJson("""{"grantedOrgId": "$reserved", "roleKeys": ["tenant_admin", "tenant_user"]}"""))
        )
        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `a created tenant's quota limits are in Redis when the creation returns`() {
        stubOrgSearch("[]")
        stubOrgCreationEchoingTheRequestedId()
        stubGrantedProjects("[]", orgId = null)
        stubProjectGrant(okJson("""{"grantId": "pg-1"}"""))

        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.post("/internal/tenants"))
            .contentType("application/json")
            .content("""{"id": "gamma", "name": "Gamma", "quotaDocuments": 12, "quotaQueriesPerDay": 34}"""))
            .andExpect(status().isOk)

        assertEquals("12", redis.opsForValue().get(QuotaLimitPublisher.documentsKey("gamma")))
        assertEquals("34", redis.opsForValue().get(QuotaLimitPublisher.queriesPerDayKey("gamma")))
    }

    @Test
    fun `a retry after a failed project grant finds its own organisation and adds only the grant`() {
        stubOrgSearch("[]")
        stubOrgCreationEchoingTheRequestedId()
        stubGrantedProjects("[]", orgId = null)
        stubProjectGrant(aResponse().withStatus(500))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value("IDENTITY_PROVIDER_ERROR"))
        assertEquals(0, tenantRows("gamma"))
        val reserved = assertNotNull(reservedOrgId("gamma"))

        // Zitadel now has the organisation the first attempt created.
        zitadel.resetMappings()
        stubOrgSearch("""[{"id": "$reserved", "name": "gamma", "state": "$ACTIVE"}]""")
        stubGrantedProjects("[]", orgId = reserved)
        stubProjectGrant(okJson("""{"grantId": "pg-1"}"""))

        createGamma().andExpect(status().isOk)

        zitadel.verify(1, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(
            2,
            postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants"))
                .withRequestBody(matchingJsonPath("$.grantedOrgId", equalTo(reserved)))
        )
        assertEquals(reserved, reservedOrgId("gamma"))
        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `an own organisation that already holds the project grant needs no Zitadel write`() {
        reserveGammaOrg()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubGrantedProjects("""[{"projectId": "$PROJECT", "grantId": "pg-1"}]""")

        createGamma().andExpect(status().isOk)

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
    }

    @Test
    fun `a tenant id that cannot be a bucket name is 400 and nothing is created anywhere`() {
        // An underscore, 54 characters, a trailing hyphen, an upper-case letter: each made a
        // tenant with a row and an organisation whose bucket could never be created.
        for (id in listOf("tenant_a", "a".repeat(54), "gamma-", "Gamma", "g")) {
            mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.post("/internal/tenants"))
                .contentType("application/json")
                .content("""{"id": "$id", "name": "Gamma"}"""))
                .andExpect(status().isBadRequest)
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.type").value("urn:docintel:problem:validation-failed"))
                .andExpect(jsonPath("$.status").value(400))
                // Exactly the contract's members: Spring MVC would add `instance`, the internal path.
                .andExpect(jsonPath("$.keys()").value(org.hamcrest.Matchers.containsInAnyOrder("type", "title", "status", "detail", "code", "request_id")))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.request_id").isNotEmpty)
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("id: id must be 2 to 53 characters")))

            assertEquals(0, tenantRows(id), id)
        }
        assertEquals(0, zitadel.allServeEvents.size)
        verify(exactly = 0) { provisioningService.createTenantBucket(any()) }
    }

    @Test
    fun `an active organisation of the tenant's name that admin-service did not create is 409 and is never granted the project`() {
        stubOrgSearch("""[{"id": "$FOREIGN_ORG", "name": "Gamma", "state": "$ACTIVE"}]""")

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("TENANT_ORG_CONFLICT"))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/granted_projects/_search")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        assertEquals(0, tenantRows("gamma"))
        verify(exactly = 0) { provisioningService.createTenantBucket(any()) }
        verify(exactly = 0) { modelProfileService.seedTenantProfiles(any()) }
    }

    @Test
    fun `a deactivated organisation of the tenant's name is 409 even when admin-service created it`() {
        reserveGammaOrg()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$INACTIVE"}]""")

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("TENANT_ORG_CONFLICT"))
            .andExpect(jsonPath("$.detail").value(not(containsString("remove"))))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations")))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `an organisation of the tenant's name created by someone else between lookup and creation is 409, not adopted`() {
        stubOrgSearchSequence(first = "[]", then = """[{"id": "$FOREIGN_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(aResponse().withStatus(409)))

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("TENANT_ORG_CONFLICT"))

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `a concurrent creation of the same tenant that won the race is followed, not refused`() {
        reserveGammaOrg()
        stubOrgSearchSequence(first = "[]", then = """[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(aResponse().withStatus(409)))
        stubGrantedProjects("""[{"projectId": "$PROJECT", "grantId": "pg-1"}]""")

        createGamma().andExpect(status().isOk)

        assertEquals(1, tenantRows("gamma"))
    }

    @Test
    fun `an existing tenant id is 409 before any Zitadel call`() {
        insertGamma()

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("TENANT_ALREADY_EXISTS"))

        zitadel.verify(0, anyRequestedFor(anyUrl()))
        assertNull(reservedOrgId("gamma"))
    }

    @Test
    fun `a failed organisation creation is 502 and no tenant row is written`() {
        stubOrgSearch("[]")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(aResponse().withStatus(403)))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(0, tenantRows("gamma"))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
        verify(exactly = 0) { provisioningService.createTenantBucket(any()) }
    }

    @Test
    fun `an organisation creation answer without the requested id is 502, not success`() {
        stubOrgSearch("[]")
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations")).willReturn(okJson("{}")))

        createGamma()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value("IDENTITY_PROVIDER_ERROR"))

        assertEquals(0, tenantRows("gamma"))
        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")))
    }

    // ---- Tenant deletion ---------------------------------------------------------------------
    //
    // The request records the deletion (202); the worker, run by hand here, does the steps.

    @Test
    fun `asking for a tenant's deletion records it, marks the tenant DELETING and calls nothing`() {
        insertGamma()

        deleteGamma()
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.tenantId").value("gamma"))
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.step").value("DEACTIVATE_ORGANISATION"))

        assertEquals("DELETING", tenantStatus("gamma"))
        zitadel.verify(0, anyRequestedFor(anyUrl()))
        verify(exactly = 0) { documentServiceClient.purgeTenant(any()) }
    }

    @Test
    fun `a deletion deactivates the organisation, waits out the tokens, removes the data and retires the id`() {
        insertGamma()
        reserveGammaOrg()
        stubTenantOrgForDeletion()
        stubDeactivate(okJson("""{"changeDate": "2026-12-16T00:00:00Z"}"""))
        deleteGamma().andExpect(status().isAccepted)

        assertEquals(1, worker.runDue())

        zitadel.verify(postRequestedFor(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")))
        assertEquals("PURGE_DOCUMENTS", deletion("gamma").step.name)
        // Tokens issued before the deactivation still work: nothing is removed yet.
        clock.advance(QUIET_PERIOD.minusSeconds(1))
        assertEquals(0, worker.runDue())
        verify(exactly = 0) { documentServiceClient.purgeTenant(any()) }
        assertEquals(1, tenantRows("gamma"))

        clock.advance(Duration.ofSeconds(1))
        assertEquals(7, worker.runDue())

        verifyOrder {
            documentServiceClient.purgeTenant("gamma")
            ragServiceClient.deleteAllConversations("gamma")
            analyticsServiceClient.deleteTenantData("gamma")
            cacheService.removeTenantEntries("gamma")
            provisioningService.deleteQdrantCollection("gamma")
            provisioningService.purgeTenantBucket("gamma")
        }
        assertEquals(0, tenantRows("gamma"))
        assertEquals(GAMMA_ORG, reservedOrgId("gamma"))
        assertTrue(retired("gamma"))
        clock.reset()
        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.get("/internal/tenants/gamma/deletion")))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("DONE"))
            .andExpect(jsonPath("$.completedAt").isNotEmpty)
    }

    @Test
    fun `the tenant row stays until document-service reports no document left`() {
        insertGamma()
        stubOrgSearch("[]")
        every { documentServiceClient.purgeTenant("gamma") } returnsMany listOf(3L, 1L, 0L)
        deleteGamma()
        worker.runDue()
        clock.advance(QUIET_PERIOD)

        assertEquals(1, worker.runDue())
        assertEquals("3 document(s) still being removed by document-service", deletion("gamma").detail)
        assertEquals(0, deletion("gamma").attempts)
        clock.advance(POLL_INTERVAL)
        assertEquals(1, worker.runDue())
        verify(exactly = 0) { ragServiceClient.deleteAllConversations(any()) }
        assertEquals(1, tenantRows("gamma"))

        clock.advance(POLL_INTERVAL)
        worker.runDue()

        verify(exactly = 3) { documentServiceClient.purgeTenant("gamma") }
        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `a failing step is retried with a growing wait and the later steps do not run before it`() {
        insertGamma()
        stubOrgSearch("[]")
        var calls = 0
        every { analyticsServiceClient.deleteTenantData("gamma") } answers {
            if (++calls <= 2) throw IllegalStateException("503 from analytics")
        }
        deleteGamma()
        worker.runDue()
        clock.advance(QUIET_PERIOD)

        worker.runDue()

        var task = deletion("gamma")
        assertEquals("PURGE_ANALYTICS", task.step.name)
        assertEquals(1, task.attempts)
        assertEquals("IllegalStateException: 503 from analytics", task.detail)
        assertEquals(clock.instant().plusSeconds(30), task.nextAttemptAt)
        verify(exactly = 0) { cacheService.removeTenantEntries(any()) }
        clock.advance(Duration.ofSeconds(29))
        assertEquals(0, worker.runDue())

        clock.advance(Duration.ofSeconds(1))
        worker.runDue()
        task = deletion("gamma")
        assertEquals(2, task.attempts)
        assertEquals(clock.instant().plusSeconds(60), task.nextAttemptAt)
        assertEquals(1, tenantRows("gamma"))

        clock.advance(Duration.ofSeconds(60))
        worker.runDue()

        // The steps before the failing one were not run again.
        verify(exactly = 1) { documentServiceClient.purgeTenant("gamma") }
        verify(exactly = 1) { ragServiceClient.deleteAllConversations("gamma") }
        verify(exactly = 3) { analyticsServiceClient.deleteTenantData("gamma") }
        assertEquals(0, tenantRows("gamma"))
        assertEquals("DONE", deletion("gamma").status.name)
    }

    @Test
    fun `a Zitadel failure is retried and no tenant data is removed meanwhile`() {
        insertGamma()
        stubTenantOrgForDeletion()
        stubDeactivate(aResponse().withStatus(500))
        deleteGamma()

        worker.runDue()

        assertEquals("DEACTIVATE_ORGANISATION", deletion("gamma").step.name)
        assertEquals(1, deletion("gamma").attempts)
        clock.advance(QUIET_PERIOD)
        stubDeactivate(okJson("""{"changeDate": "2026-12-16T00:00:00Z"}"""))
        assertEquals(1, worker.runDue())
        // The quiet period starts when the deactivation succeeded, not when it was first tried.
        verify(exactly = 0) { documentServiceClient.purgeTenant(any()) }
        assertEquals(clock.instant().plus(QUIET_PERIOD), deletion("gamma").nextAttemptAt)
    }

    @Test
    fun `the organisation that owns the DocIntel project is never deactivated and the deletion is blocked`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$PLATFORM_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubProjectOwner(PLATFORM_ORG)
        deleteGamma()

        worker.runDue()
        clock.advance(Duration.ofDays(1))
        assertEquals(0, worker.runDue())

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations/$PLATFORM_ORG/deactivate")))
        assertEquals("BLOCKED", deletion("gamma").status.name)
        assertEquals(1, tenantRows("gamma"))
        verify(exactly = 0) { documentServiceClient.purgeTenant(any()) }
    }

    @Test
    fun `an organisation that holds no grant of the DocIntel project is never deactivated`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubProjectOwner(PLATFORM_ORG)
        stubGrantedProjects("[]")
        deleteGamma()

        worker.runDue()

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")))
        assertEquals("BLOCKED", deletion("gamma").status.name)
    }

    @Test
    fun `asking again for a blocked deletion makes it due again, and for a running one changes nothing`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$PLATFORM_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubProjectOwner(PLATFORM_ORG)
        deleteGamma()
        worker.runDue()
        // The operator removed the cause: the organisation of that name is gone.
        stubOrgSearch("[]")

        deleteGamma().andExpect(status().isAccepted).andExpect(jsonPath("$.status").value("PENDING"))
        assertEquals(1, worker.runDue())
        val running = deletion("gamma")
        assertEquals("PURGE_DOCUMENTS", running.step.name)

        deleteGamma().andExpect(status().isAccepted)

        assertEquals(running, deletion("gamma"))
    }

    @Test
    fun `a row written under the tenant after its removal keeps the tenant row, and the removals are run again`() {
        insertGamma()
        stubOrgSearch("[]")
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS admin.late_writes (tenant_id VARCHAR(64) REFERENCES admin.tenants(id))")
        jdbcTemplate.update("INSERT INTO admin.late_writes VALUES ('gamma')")
        try {
            // What document-service does when asked again: it removes the late row.
            var asked = 0
            every { documentServiceClient.purgeTenant("gamma") } answers {
                if (++asked == 2) jdbcTemplate.execute("DELETE FROM admin.late_writes")
                0L
            }
            deleteGamma()
            worker.runDue()
            clock.advance(QUIET_PERIOD)

            worker.runDue()

            val task = deletion("gamma")
            assertEquals("PURGE_DOCUMENTS", task.step.name)
            assertEquals("PENDING", task.status.name)
            assertEquals(1, task.attempts)
            assertEquals(clock.instant().plus(MAX_BACKOFF), task.nextAttemptAt)
            assertTrue(task.detail!!.contains("late_writes"), task.detail)
            assertEquals(1, tenantRows("gamma"))
            assertTrue(!retired("gamma"))

            clock.advance(MAX_BACKOFF)
            worker.runDue()

            assertEquals(0, tenantRows("gamma"))
            assertTrue(retired("gamma"))
            verify(exactly = 2) { ragServiceClient.deleteAllConversations("gamma") }
            verify(exactly = 2) { provisioningService.purgeTenantBucket("gamma") }
        } finally {
            jdbcTemplate.execute("DROP TABLE admin.late_writes")
        }
    }

    @Test
    fun `a removal analytics-service has queued and not finished is waited for, not counted as a failure`() {
        insertGamma()
        stubOrgSearch("[]")
        var calls = 0
        every { analyticsServiceClient.deleteTenantData("gamma") } answers {
            if (++calls == 1) {
                throw HttpServerErrorException.create(
                    HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", HttpHeaders(),
                    """{"status":503,"code":"TENANT_REMOVAL_PENDING","detail":"x"}""".toByteArray(), Charsets.UTF_8,
                )
            }
        }
        deleteGamma()
        worker.runDue()
        clock.advance(QUIET_PERIOD)

        worker.runDue()

        val task = deletion("gamma")
        assertEquals("PURGE_ANALYTICS", task.step.name)
        assertEquals(0, task.attempts)
        assertEquals(clock.instant().plus(POLL_INTERVAL), task.nextAttemptAt)
        clock.advance(POLL_INTERVAL)
        worker.runDue()
        assertEquals("DONE", deletion("gamma").status.name)
    }

    @Test
    fun `a step whose worker overran its lease is run again and its late result is not recorded`() {
        insertGamma()
        stubOrgSearch("[]")
        deleteGamma()
        worker.runDue()
        clock.advance(QUIET_PERIOD)
        // The first worker's call to document-service takes longer than the lease; while it
        // runs, a second worker claims the task and finishes the deletion.
        var finishedBySecondWorker: TenantDeletionTask? = null
        var overlapped = false
        every { documentServiceClient.purgeTenant("gamma") } answers {
            if (!overlapped) {
                overlapped = true
                clock.advance(LEASE.plusSeconds(1))
                worker.runDue()
                finishedBySecondWorker = deletion("gamma")
                clock.advance(Duration.ofSeconds(5))
            }
            0L
        }

        worker.runDue()

        // The first worker's result would have set the step to PURGE_CONVERSATIONS and the
        // update time to five seconds later; the row is exactly as the second worker left it.
        assertEquals("DONE", finishedBySecondWorker!!.status.name)
        assertEquals("REMOVE_TENANT", finishedBySecondWorker!!.step.name)
        assertEquals(finishedBySecondWorker, deletion("gamma"))
        assertEquals(0, tenantRows("gamma"))
        verify(exactly = 2) { documentServiceClient.purgeTenant("gamma") }
        verify(exactly = 1) { ragServiceClient.deleteAllConversations("gamma") }
    }

    @Test
    fun `a deleted tenant's id is refused with 409 TENANT_ID_RETIRED before any Zitadel call`() {
        insertGamma()
        reserveGammaOrg()
        stubOrgSearch("[]")
        deleteGammaToTheEnd()
        zitadel.resetAll()

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("TENANT_ID_RETIRED"))

        zitadel.verify(0, anyRequestedFor(anyUrl()))
        assertEquals(0, tenantRows("gamma"))
        verify(exactly = 0) { modelProfileService.seedTenantProfiles(any()) }
    }

    @Test
    fun `a tenant being deleted cannot be created again`() {
        insertGamma()
        deleteGamma()

        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("TENANT_ALREADY_EXISTS"))
    }

    @Test
    fun `deleting a tenant created before reservations existed retires its id too`() {
        insertGamma()
        stubOrgSearch("[]")

        deleteGammaToTheEnd()

        assertTrue(retired("gamma"))
        createGamma()
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("TENANT_ID_RETIRED"))
    }

    @Test
    fun `retiring an id twice keeps the first deletion time`() {
        jdbcTemplate.update(
            "INSERT INTO admin.tenant_zitadel_orgs (tenant_id, zitadel_org_id, deleted_at) VALUES (?, ?, ?)",
            "gamma", GAMMA_ORG, java.sql.Timestamp.from(java.time.Instant.parse("2026-01-01T00:00:00Z")),
        )
        insertGamma()
        stubOrgSearch("[]")

        deleteGammaToTheEnd()

        assertEquals(
            java.time.Instant.parse("2026-01-01T00:00:00Z"),
            jdbcTemplate.queryForObject("SELECT deleted_at FROM admin.tenant_zitadel_orgs WHERE tenant_id = 'gamma'", java.sql.Timestamp::class.java)!!.toInstant(),
        )
        assertEquals(GAMMA_ORG, reservedOrgId("gamma"))
    }

    @Test
    fun `deleting an unknown tenant is 404 and records nothing`() {
        deleteGamma()
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.code").value("TENANT_NOT_FOUND"))

        assertEquals(0, worker.runDue())
        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.get("/internal/tenants/gamma/deletion")))
            .andExpect(status().isNotFound).andExpect(jsonPath("$.code").value("TENANT_DELETION_NOT_FOUND"))
    }

    @Test
    fun `the default tenant is never deleted`() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "default", "Default")

        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.delete("/internal/tenants/default")))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("TENANT_PROTECTED"))

        assertEquals("ACTIVE", tenantStatus("default"))
        assertEquals(0, worker.runDue())
    }

    @Test
    fun `an organisation that is already inactive is not deactivated again and deletion proceeds`() {
        insertGamma()
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$INACTIVE"}]""")

        deleteGammaToTheEnd()

        zitadel.verify(0, postRequestedFor(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")))
        assertEquals(0, tenantRows("gamma"))
    }

    @Test
    fun `a tenant without an organisation is deleted without a Zitadel write`() {
        insertGamma()
        stubOrgSearch("[]")

        deleteGammaToTheEnd()

        zitadel.verify(1, anyRequestedFor(anyUrl()))
        assertEquals(0, tenantRows("gamma"))
    }

    // ---- User listing ------------------------------------------------------------------------

    @Test
    fun `listing users returns each user with the role of their grant`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubUserSearch(
            okJson(
                """{"details": {"totalResult": "1"}, "result": [{"id": "u1", "userName": "ann", "human": {"profile": {"firstName": "Ann", "lastName": "Lee"}, "email": {"email": "ann@gamma.local"}}}]}"""
            )
        )
        stubUserGrants("u1", okJson("""{"result": [{"id": "g1", "projectId": "$PROJECT", "roleKeys": ["tenant_admin"], "state": "$GRANT_ACTIVE"}]}"""))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].id").value("u1"))
            .andExpect(jsonPath("$[0].email").value("ann@gamma.local"))
            .andExpect(jsonPath("$[0].name").value("Ann Lee"))
            .andExpect(jsonPath("$[0].role").value("tenant_admin"))

        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/users/_search")).withHeader("x-zitadel-orgid", equalTo(GAMMA_ORG))
        )
    }

    @Test
    fun `a user whose DocIntel grant is deactivated, or who has none, is listed without a role`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubUserSearch(okJson("""{"result": [{"id": "u1", "userName": "ann"}, {"id": "u2", "userName": "bob"}, {"id": "u3", "userName": "cy"}]}"""))
        stubUserGrants("u1", okJson("""{"result": [{"id": "g1", "projectId": "$PROJECT", "roleKeys": ["tenant_admin"], "state": "USER_GRANT_STATE_INACTIVE"}]}"""))
        stubUserGrants("u2", okJson("""{"result": [{"id": "g2", "projectId": "other-project", "roleKeys": ["tenant_admin"], "state": "$GRANT_ACTIVE"}]}"""))
        stubUserGrants("u3", okJson("""{"result": [{"id": "g3", "projectId": "$PROJECT", "roleKeys": ["unknown_key"], "state": "$GRANT_ACTIVE"}]}"""))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].role").value(""))
            .andExpect(jsonPath("$[1].role").value(""))
            .andExpect(jsonPath("$[2].role").value(""))
    }

    @Test
    fun `listing users reads every page of the user search`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        val firstPage = (1..100).joinToString(",") { """{"id": "u$it", "userName": "user$it"}""" }
        stubUserSearchPage(offset = 0, okJson("""{"details": {"totalResult": "101"}, "result": [$firstPage]}"""))
        stubUserSearchPage(offset = 100, okJson("""{"details": {"totalResult": "101"}, "result": [{"id": "u101", "userName": "user101"}]}"""))
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/grants/_search")).willReturn(okJson("""{"result": []}""")))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(101))
            .andExpect(jsonPath("$[100].id").value("u101"))

        zitadel.verify(2, postRequestedFor(urlPathEqualTo("/management/v1/users/_search")))
        zitadel.verify(
            postRequestedFor(urlPathEqualTo("/management/v1/users/_search"))
                .withRequestBody(equalToJson("""{"query": {"offset": 100, "limit": 100, "asc": true}, "sortingColumn": "USER_FIELD_NAME_CREATION_DATE"}"""))
        )
    }

    @Test
    fun `listing users pages on until a short page when Zitadel omits the total`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        val fullPage = (1..100).joinToString(",") { """{"id": "u$it", "userName": "user$it"}""" }
        stubUserSearchPage(offset = 0, okJson("""{"result": [$fullPage]}"""))
        stubUserSearchPage(offset = 100, okJson("""{"result": [{"id": "u101", "userName": "user101"}]}"""))
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/grants/_search")).willReturn(okJson("""{"result": []}""")))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(101))

        zitadel.verify(2, postRequestedFor(urlPathEqualTo("/management/v1/users/_search")))
    }

    @Test
    fun `listing users ends on an empty page after an exactly full one`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        val fullPage = (1..100).joinToString(",") { """{"id": "u$it", "userName": "user$it"}""" }
        stubUserSearchPage(offset = 0, okJson("""{"details": {"totalResult": "100"}, "result": [$fullPage]}"""))
        stubUserSearchPage(offset = 100, okJson("""{"details": {"totalResult": "100"}}"""))
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/grants/_search")).willReturn(okJson("""{"result": []}""")))

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(100))

        zitadel.verify(2, postRequestedFor(urlPathEqualTo("/management/v1/users/_search")))
    }

    @Test
    fun `a tenant without an organisation has no users`() {
        stubOrgSearch("[]")

        listGammaUsers()
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(0))
    }

    @Test
    fun `a failed organisation lookup on the user list is 502, not an empty list`() {
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations/_search")).willReturn(aResponse().withStatus(503)))

        listGammaUsers()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value("IDENTITY_PROVIDER_ERROR"))
    }

    @Test
    fun `a failed user search is 502, not an empty list`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubUserSearch(aResponse().withStatus(403))

        listGammaUsers()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value("IDENTITY_PROVIDER_ERROR"))
    }

    @Test
    fun `a failed grant lookup for one user is 502, not that user listed with the lowest role`() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubUserSearch(okJson("""{"result": [{"id": "u1", "userName": "ann"}]}"""))
        stubUserGrants("u1", aResponse().withStatus(500))

        listGammaUsers()
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.code").value("IDENTITY_PROVIDER_ERROR"))
    }

    // ---- helpers -----------------------------------------------------------------------------

    private fun tenantRows(id: String): Int =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM admin.tenants WHERE id = ?", Int::class.java, id)!!

    private fun reservedOrgId(tenantId: String): String? =
        jdbcTemplate.queryForList("SELECT zitadel_org_id FROM admin.tenant_zitadel_orgs WHERE tenant_id = ?", String::class.java, tenantId)
            .singleOrNull()

    private fun retired(tenantId: String): Boolean =
        jdbcTemplate.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM admin.tenant_zitadel_orgs WHERE tenant_id = ? AND deleted_at IS NOT NULL)",
            Boolean::class.java, tenantId,
        ) == true

    private fun insertGamma() {
        jdbcTemplate.update("INSERT INTO admin.tenants (id, name) VALUES (?, ?)", "gamma", "Gamma")
    }

    /** As if an earlier attempt to create gamma had reserved GAMMA_ORG. */
    private fun reserveGammaOrg() {
        jdbcTemplate.update("INSERT INTO admin.tenant_zitadel_orgs (tenant_id, zitadel_org_id) VALUES (?, ?)", "gamma", GAMMA_ORG)
    }

    private fun stubOrgSearch(resultJson: String) {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .withRequestBody(matchingJsonPath("$.queries[0].nameQuery.name", equalTo("gamma")))
                .willReturn(okJson("""{"result": $resultJson}"""))
        )
    }

    /** The first organisation search answers [first], every later one [then]. */
    private fun stubOrgSearchSequence(first: String, then: String) {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .inScenario("org search").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(okJson("""{"result": $first}""")).willSetStateTo("searched")
        )
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations/_search"))
                .inScenario("org search").whenScenarioStateIs("searched")
                .willReturn(okJson("""{"result": $then}"""))
        )
    }

    /** Zitadel's AddOrganization answers with the id it was asked to use. */
    private fun stubOrgCreationEchoingTheRequestedId() {
        zitadel.stubFor(
            post(urlPathEqualTo("/v2/organizations"))
                .willReturn(
                    okJson("""{"organizationId": "{{jsonPath request.body '$.organizationId'}}"}""")
                        .withTransformers("response-template")
                )
        )
    }

    private fun stubGrantedProjects(resultJson: String, orgId: String? = GAMMA_ORG) {
        val request = post(urlPathEqualTo("/management/v1/granted_projects/_search"))
        if (orgId != null) request.withHeader("x-zitadel-orgid", equalTo(orgId))
        zitadel.stubFor(request.willReturn(okJson("""{"result": $resultJson}""")))
    }

    private fun stubProjectGrant(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/projects/$PROJECT/grants")).willReturn(response))
    }

    private fun stubProjectOwner(orgId: String) {
        zitadel.stubFor(
            get(urlPathEqualTo("/management/v1/projects/$PROJECT"))
                .willReturn(okJson("""{"project": {"id": "$PROJECT", "details": {"resourceOwner": "$orgId"}}}"""))
        )
    }

    /** gamma's organisation is active, holds the project grant, and the platform org owns the project. */
    private fun stubTenantOrgForDeletion() {
        stubOrgSearch("""[{"id": "$GAMMA_ORG", "name": "gamma", "state": "$ACTIVE"}]""")
        stubProjectOwner(PLATFORM_ORG)
        stubGrantedProjects("""[{"projectId": "$PROJECT", "grantId": "pg-1"}]""")
    }

    private fun stubDeactivate(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/v2/organizations/$GAMMA_ORG/deactivate")).willReturn(response))
    }

    private fun stubUserSearch(response: ResponseDefinitionBuilder) {
        zitadel.stubFor(post(urlPathEqualTo("/management/v1/users/_search")).willReturn(response))
    }

    private fun stubUserSearchPage(offset: Int, response: ResponseDefinitionBuilder) {
        zitadel.stubFor(
            post(urlPathEqualTo("/management/v1/users/_search"))
                .withHeader("x-zitadel-orgid", equalTo(GAMMA_ORG))
                .withRequestBody(matchingJsonPath("$.query.offset", equalTo(offset.toString())))
                .willReturn(response)
        )
    }

    private fun stubUserGrants(userId: String, response: ResponseDefinitionBuilder) {
        zitadel.stubFor(
            post(urlPathEqualTo("/management/v1/users/grants/_search"))
                .withHeader("x-zitadel-orgid", equalTo(GAMMA_ORG))
                .withRequestBody(matchingJsonPath("$.queries[0].userIdQuery.userId", equalTo(userId)))
                .willReturn(response)
        )
    }

    private fun createGamma(): ResultActions =
        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.post("/internal/tenants"))
            .contentType("application/json")
            .content("""{"id": "gamma", "name": "Gamma"}"""))

    private fun tenantStatus(id: String): String =
        jdbcTemplate.queryForObject("SELECT status FROM admin.tenants WHERE id = ?", String::class.java, id)!!

    private fun deletion(tenantId: String): TenantDeletionTask = assertNotNull(deletionTasks.find(tenantId))

    /** Request, deactivation, the quiet period, then every remaining step. */
    private fun deleteGammaToTheEnd() {
        deleteGamma().andExpect(status().isAccepted)
        worker.runDue()
        clock.advance(QUIET_PERIOD)
        worker.runDue()
        assertEquals("DONE", deletion("gamma").status.name)
        clock.reset()
    }

    private fun deleteGamma(): ResultActions =
        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.delete("/internal/tenants/gamma")))

    private fun listGammaUsers(): ResultActions =
        mockMvc.perform(asPlatformAdmin(MockMvcRequestBuilders.get("/internal/tenants/gamma/users")))

    private fun asPlatformAdmin(request: MockHttpServletRequestBuilder): MockHttpServletRequestBuilder =
        // Issued at the test clock's time, which verifies it: a token issued at the real time
        // would be from the future or the past once the clock is frozen or moved.
        request.header(
            "X-Internal-Identity",
            TestIdentity.sign(
                TestIdentity.claims(tenantId = "platform", userId = "caller", role = "platform_admin", issuedAt = clock.instant()),
            ),
        )
}
