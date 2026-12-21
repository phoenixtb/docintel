package com.docintel.document.repository

import com.docintel.document.entity.IngestCheckpoint
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

interface IngestCheckpointRepository : JpaRepository<IngestCheckpoint, UUID> {

    fun findByDocumentIdAndTenantId(documentId: UUID, tenantId: String): IngestCheckpoint?

    /** The document's checkpoint goes with the run's outcome: inside the transaction that records it. */
    @Modifying
    @Transactional(propagation = Propagation.MANDATORY)
    @Query("DELETE FROM IngestCheckpoint c WHERE c.documentId = :documentId")
    fun deleteOfDocument(documentId: UUID): Int
}
