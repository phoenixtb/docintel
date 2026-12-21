package com.docintel.document.controller

import com.docintel.document.BaseIntegrationTest
import com.docintel.document.entity.Document
import com.docintel.document.entity.ProcessingStatus
import com.docintel.document.messaging.DocumentStreamPublisher
import com.docintel.document.repository.DocumentRepository
import com.docintel.document.repository.IngestCheckpointRepository
import com.docintel.document.service.DocumentService
import com.docintel.document.service.IngestCheckpointService
import com.docintel.document.service.CheckpointState
import com.docintel.document.service.VectorStoreClient
import com.docintel.document.tenant.TenantContextHolder
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.MediaType
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A sharded PDF run's checkpoint, through the internal API and a real PostgreSQL: only the run
 * the document waits for saves or reads one, and the run's outcome removes it.
 */
@AutoConfigureMockMvc(addFilters = false)
class IngestCheckpointTest : BaseIntegrationTest() {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var documents: DocumentRepository
    @Autowired private lateinit var checkpoints: IngestCheckpointRepository
    @Autowired private lateinit var documentService: DocumentService
    @Autowired private lateinit var checkpointService: IngestCheckpointService
    @Autowired private lateinit var transactions: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate

    @MockkBean private lateinit var vectorStoreClient: VectorStoreClient
    @MockkBean(relaxed = true) private lateinit var documentStreamPublisher: DocumentStreamPublisher

    private val tenant = "checkpoint-tenant"

    @BeforeEach
    fun clean() {
        checkpoints.deleteAllInBatch()
        documents.deleteAllInBatch()
        jdbc.update("DELETE FROM documents.documents WHERE filename LIKE 'rls-%'")  // cascades to checkpoints
    }

    @AfterEach
    fun clearTenant() = TenantContextHolder.clear()

    private fun document(run: UUID?, status: ProcessingStatus = ProcessingStatus.PROCESSING): Document =
        documents.saveAndFlush(
            Document(
                id = UUID.randomUUID(), tenantId = tenant, filename = "long.pdf", filePath = "docs/long/original.pdf",
                status = status, ingestAttemptId = run, createdAt = Instant.now(), updatedAt = Instant.now(),
            )
        )

    private fun body(lastCompletedPage: Int, chunkCount: Int, totalPages: Int = 300, domain: String? = "legal") =
        objectMapper.writeValueAsString(
            mapOf(
                "lastCompletedPage" to lastCompletedPage, "chunkCount" to chunkCount,
                "totalPages" to totalPages, "domain" to domain,
            )
        )

    private fun save(doc: UUID, run: UUID, json: String, tenantId: String = tenant): ResultActions = mockMvc.perform(
        put("/internal/documents/$doc/ingest-runs/$run/checkpoint")
            .header("X-Tenant-Id", tenantId).contentType(MediaType.APPLICATION_JSON).content(json)
    )

    private fun read(doc: UUID, run: UUID, tenantId: String = tenant): ResultActions = mockMvc.perform(
        get("/internal/documents/$doc/ingest-runs/$run/checkpoint").header("X-Tenant-Id", tenantId)
    )

    @Test
    fun `the run a document waits for reads back the checkpoint it saved last`() {
        val run = UUID.randomUUID()
        val doc = document(run)

        save(doc.id, run, body(lastCompletedPage = 49, chunkCount = 120)).andExpect(status().isNoContent)
        save(doc.id, run, body(lastCompletedPage = 99, chunkCount = 260)).andExpect(status().isNoContent)

        read(doc.id, run)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.lastCompletedPage").value(99))
            .andExpect(jsonPath("$.chunkCount").value(260))
            .andExpect(jsonPath("$.totalPages").value(300))
            .andExpect(jsonPath("$.domain").value("legal"))
        assertEquals(1, checkpoints.count())
    }

    @Test
    fun `a run that has saved nothing gets 404 CHECKPOINT_NOT_FOUND`() {
        val run = UUID.randomUUID()
        val doc = document(run)

        read(doc.id, run)
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.code").value("CHECKPOINT_NOT_FOUND"))
    }

    @Test
    fun `a new run does not continue the checkpoint an earlier run left, and replaces it with its own`() {
        // A reprocess (or an upload of the content again) names a new run; the earlier run's
        // pages were written for a document that may have changed meanwhile.
        val earlier = UUID.randomUUID()
        val doc = document(earlier)
        save(doc.id, earlier, body(lastCompletedPage = 99, chunkCount = 260)).andExpect(status().isNoContent)
        val next = UUID.randomUUID()
        documents.saveAndFlush(documents.findById(doc.id).orElseThrow().apply { ingestAttemptId = next })

        read(doc.id, next).andExpect(status().isNotFound)

        save(doc.id, next, body(lastCompletedPage = 49, chunkCount = 100, domain = null)).andExpect(status().isNoContent)
        read(doc.id, next)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.lastCompletedPage").value(49))
            .andExpect(jsonPath("$.domain").doesNotExist())
    }

    @Test
    fun `a run the document no longer waits for gets 409 and saves nothing`() {
        val doc = document(UUID.randomUUID())
        val earlier = UUID.randomUUID()

        save(doc.id, earlier, body(49, 120))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("INGEST_RUN_SUPERSEDED"))
        read(doc.id, earlier)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code").value("INGEST_RUN_SUPERSEDED"))
        assertEquals(0, checkpoints.count())
    }

    @Test
    fun `a document being deleted, one that is gone and another tenant's refuse the checkpoint`() {
        val run = UUID.randomUUID()
        val deleting = document(run, ProcessingStatus.DELETING)
        val owned = document(run)

        save(deleting.id, run, body(49, 120)).andExpect(status().isConflict)
        save(UUID.randomUUID(), run, body(49, 120)).andExpect(status().isConflict)
        save(owned.id, run, body(49, 120), tenantId = "another-tenant").andExpect(status().isConflict)
        read(owned.id, run, tenantId = "another-tenant").andExpect(status().isConflict)
        assertEquals(0, checkpoints.count())
    }

    @Test
    fun `a second delivery of the run that finished a document saves no checkpoint and goes on`() {
        val run = UUID.randomUUID()
        val doc = document(run, ProcessingStatus.COMPLETED)

        save(doc.id, run, body(49, 120)).andExpect(status().isNoContent)

        assertEquals(0, checkpoints.count())
        read(doc.id, run).andExpect(status().isNotFound)
    }

    @Test
    fun `completing or failing the document removes its run's checkpoint`() {
        val run = UUID.randomUUID()
        val completed = document(run)
        val failed = document(run)
        save(completed.id, run, body(299, 700)).andExpect(status().isNoContent)
        save(failed.id, run, body(99, 260)).andExpect(status().isNoContent)

        assertTrue(documentService.markDocumentCompleted(completed.id, tenant, chunkCount = 700, attemptId = run))
        assertTrue(documentService.markDocumentFailed(failed.id, tenant, "parser gave up", attemptId = run))

        assertNull(checkpoints.findByDocumentIdAndTenantId(completed.id, tenant))
        assertNull(checkpoints.findByDocumentIdAndTenantId(failed.id, tenant))
    }

    @Test
    fun `an outcome that names no run, the sweeper's give-up, removes the checkpoint too`() {
        val run = UUID.randomUUID()
        val doc = document(run)
        save(doc.id, run, body(99, 260)).andExpect(status().isNoContent)

        assertTrue(documentService.markDocumentFailed(doc.id, tenant, "gave up after 3 attempts"))

        assertNull(checkpoints.findByDocumentIdAndTenantId(doc.id, tenant))
    }

    @Test
    fun `a checkpoint save that meets a reprocess in progress waits for it and is then refused`() {
        val earlier = UUID.randomUUID()
        val doc = document(earlier)
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // What a reprocess does to the row, held open: the lock, and another run to wait for.
            val reprocess = pool.submit {
                transactions.execute {
                    val row = documents.findForUpdate(doc.id, tenant)!!
                    row.ingestAttemptId = UUID.randomUUID()
                    documents.save(row)
                    holding.countDown()
                    assertTrue(release.await(30, TimeUnit.SECONDS))
                }
            }
            assertTrue(holding.await(30, TimeUnit.SECONDS))
            val saved = pool.submit<Boolean> {
                checkpointService.save(doc.id, tenant, earlier, CheckpointState(49, 120, 300, "legal"))
            }
            awaitSessionWaitingForLock()
            release.countDown()
            reprocess.get(30, TimeUnit.SECONDS)

            assertEquals(false, saved.get(30, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(0, checkpoints.count())
    }

    private fun awaitSessionWaitingForLock() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Int::class.java) == 0) {
            check(System.nanoTime() < deadline) { "no session waited for the row lock" }
            Thread.onSpinWait()
        }
    }

    // The two tests below work on the Flyway-migrated tables in schema `documents`, which carry the
    // checks and the row-level security policies; the tests above go through JPA.

    /** A document and its run's checkpoint, inserted into the migrated tables as the owner. */
    private fun migratedCheckpoint(tenantId: String, values: String = "49, 120, 300, 'legal'"): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO documents.documents (id, tenant_id, filename, file_path) VALUES (?, ?, ?, ?)",
            id, tenantId, "rls-$id.pdf", "docs/rls/$id",
        )
        jdbc.update(
            "INSERT INTO documents.processing_checkpoints (document_id, tenant_id, attempt_id, " +
                "last_completed_page, chunk_count_so_far, total_pages, domain, updated_at) " +
                "VALUES (?, ?, ?, $values, now())",
            id, tenantId, UUID.randomUUID(),
        )
        return id
    }

    @Test
    fun `the database refuses a checkpoint outside its pages, with a negative count or a blank domain`() {
        migratedCheckpoint(tenant, "-1, 0, 1, NULL")  // the smallest valid one
        // last_completed_page, chunk_count_so_far, total_pages, domain
        val refused = listOf("0, 0, 0, NULL", "3, 0, 3, NULL", "-2, 0, 3, NULL", "0, -1, 3, NULL", "0, 0, 3, ' '")
        for (values in refused) {
            val error = assertThrows(DataIntegrityViolationException::class.java, { migratedCheckpoint(tenant, values) }, values)
            assertTrue(error.message!!.contains("processing_checkpoints_"), "$values: ${error.message}")
        }
    }

    @Test
    fun `the application role reaches only the checkpoints of the tenant it works for`() {
        migratedCheckpoint(tenant)
        val other = migratedCheckpoint("other-tenant")
        TenantContextHolder.setTenantId(tenant)

        val seen = asApplicationRole { statement ->
            statement.executeQuery("SELECT count(*) FROM documents.processing_checkpoints WHERE document_id IN " +
                "(SELECT id FROM documents.documents WHERE filename LIKE 'rls-%')").use { it.next(); it.getLong(1) }
        }
        val removed = asApplicationRole { it.executeUpdate("DELETE FROM documents.processing_checkpoints") }

        assertEquals(1L, seen)
        assertEquals(1, removed)
        assertEquals(
            listOf(other),
            jdbc.queryForList("SELECT document_id FROM documents.processing_checkpoints", UUID::class.java),
        )
    }

    /** [work] as `docintel_app`, the role the policies apply to, with the thread's tenant on the session. */
    private fun <T> asApplicationRole(work: (java.sql.Statement) -> T): T =
        jdbc.execute(ConnectionCallback { connection ->
            connection.createStatement().use { statement ->
                statement.execute("GRANT USAGE ON SCHEMA documents TO docintel_app")
                statement.execute("SET ROLE docintel_app")
                try {
                    work(statement)
                } finally {
                    statement.execute("RESET ROLE")
                }
            }
        })!!

    @Test
    fun `a result that does not move the document leaves the run's checkpoint`() {
        val run = UUID.randomUUID()
        val doc = document(run)
        save(doc.id, run, body(99, 260)).andExpect(status().isNoContent)

        assertEquals(false, documentService.markDocumentFailed(doc.id, tenant, "stale", attemptId = UUID.randomUUID()))

        assertEquals(99, checkpoints.findByDocumentIdAndTenantId(doc.id, tenant)?.lastCompletedPage)
    }

    @Test
    fun `a checkpoint outside its own pages, with a negative count or an overlong domain is refused as malformed`() {
        val run = UUID.randomUUID()
        val doc = document(run)
        val malformed = listOf(
            body(lastCompletedPage = 300, chunkCount = 1, totalPages = 300),
            body(lastCompletedPage = -2, chunkCount = 0),
            body(lastCompletedPage = 0, chunkCount = 0, totalPages = 0),
            body(lastCompletedPage = 0, chunkCount = -1),
            body(lastCompletedPage = 0, chunkCount = 0, domain = "x".repeat(65)),
            body(lastCompletedPage = 0, chunkCount = 0, domain = " "),
            """{"chunkCount": 1, "totalPages": 3}""",
        )

        for (json in malformed) {
            save(doc.id, run, json)
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"))
        }
        save(doc.id, run, body(lastCompletedPage = -1, chunkCount = 0, domain = "x".repeat(64)))
            .andExpect(status().isNoContent)
    }
}
