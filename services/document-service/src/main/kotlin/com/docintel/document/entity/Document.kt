package com.docintel.document.entity

import com.docintel.document.domain.Classification
import com.docintel.document.domain.DocumentAcl
import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.domain.Persistable
import java.time.Instant
import java.util.UUID

enum class ProcessingStatus {
    PENDING,
    PROCESSING,
    COMPLETED,
    FAILED,
    /** Document is queued for async cleanup (Qdrant + object store). Hidden from user-facing queries. */
    DELETING
}

@Entity
@Table(name = "documents")
data class Document(
    @Id
    @get:JvmName("documentId")
    val id: UUID,

    @Column(name = "tenant_id", nullable = false)
    val tenantId: String,

    @Column(nullable = false, columnDefinition = "text")
    var filename: String,

    @Column(name = "content_type")
    var contentType: String? = null,

    @Column(name = "file_size")
    var fileSize: Long = 0,

    @Column(name = "file_path", nullable = false, columnDefinition = "text")
    var filePath: String,

    @Enumerated(EnumType.STRING)
    var status: ProcessingStatus = ProcessingStatus.PENDING,

    @Column(name = "chunk_count")
    var chunkCount: Int = 0,

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    var metadata: Map<String, String> = emptyMap(),

    @Column(name = "error_message")
    var errorMessage: String? = null,

    /** Full 64-char sha256 hex of (tenant_id + file_bytes). Stored for observability/dedup queries. */
    @Column(name = "content_hash")
    val contentHash: String? = null,

    /** Null for manual browser uploads; populated for data-loader-originated documents. */
    @Column(name = "data_source_id")
    var dataSourceId: UUID? = null,

    /**
     * Who may read the document beyond belonging to its tenant ([DocumentAcl]): the wire form
     * of its classification, and the roles and users allowed. Set at upload, sent to ingestion
     * in `documents.ready` and stamped on every chunk.
     */
    @Column(nullable = false)
    var classification: String = Classification.INTERNAL.wire,

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "allowed_roles", nullable = false, columnDefinition = "text[]")
    var allowedRoles: List<String> = emptyList(),

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "allowed_users", nullable = false, columnDefinition = "text[]")
    var allowedUsers: List<String> = emptyList(),

    /** Set by whoever creates the row, from the injected clock. */
    @Column(name = "created_at")
    val createdAt: Instant,

    /**
     * Last change of the row, and the heartbeat of a running ingestion: the sweeper treats an
     * unfinished document as stuck once this is older than the stale window. Written explicitly
     * by every change, never by a JPA callback, so guarded bulk updates and entity saves agree.
     */
    @Column(name = "updated_at")
    var updatedAt: Instant,

    /** How often the document was queued for ingestion since its last upload. */
    @Column(name = "ingest_attempts", nullable = false)
    var ingestAttempts: Int = 0,

    /**
     * The ingestion run the document is waiting for: new when the document is started (upload,
     * re-upload, reprocess), kept when a silent run is queued again. Sent in `documents.ready`
     * and echoed in `ingestion.complete`; a result naming another run is out of date. Null
     * until first queued.
     */
    @Column(name = "ingest_attempt_id")
    var ingestAttemptId: UUID? = null,

    /**
     * Optimistic lock. Entity saves fail on a concurrent change instead of overwriting it; the
     * guarded status updates in DocumentRepository increment it themselves.
     */
    @Version
    @Column(nullable = false)
    var version: Long = 0,
) : Persistable<UUID> {

    /**
     * The id is assigned (it is the content hash), so Spring Data cannot tell a new document
     * from a stored one by a missing id, and would merge: load the row with that id and
     * overwrite it. A new instance must be inserted instead, so that a row that already has the
     * id (another tenant's, or a concurrent upload's) is a constraint violation, not a row
     * taken over.
     */
    @Transient
    private var stored: Boolean = false

    var acl: DocumentAcl
        get() = DocumentAcl(
            // The column is constrained; a value outside it is read as the most restrictive.
            Classification.ofWire(classification) ?: Classification.RESTRICTED,
            allowedRoles,
            allowedUsers,
        )
        set(value) {
            classification = value.classification.wire
            allowedRoles = value.allowedRoles
            allowedUsers = value.allowedUsers
        }

    override fun getId(): UUID = id

    override fun isNew(): Boolean = !stored

    @PostLoad
    @PostPersist
    fun markStored() {
        stored = true
    }
}
