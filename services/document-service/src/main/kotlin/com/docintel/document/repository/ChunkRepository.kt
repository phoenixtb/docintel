package com.docintel.document.repository

import com.docintel.document.entity.Chunk
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Repository
interface ChunkRepository : JpaRepository<Chunk, UUID> {
    
    fun findByDocumentId(documentId: UUID): List<Chunk>
    
    fun findByDocumentIdOrderByChunkIndex(documentId: UUID): List<Chunk>
    
    fun countByDocumentId(documentId: UUID): Long

    @Modifying
    @Transactional
    @Query("DELETE FROM Chunk c WHERE c.documentId = :documentId")
    fun deleteByDocumentId(documentId: UUID): Int

    /**
     * Removes the document's chunks that run [attemptId] did not write: those of other runs
     * and those from before runs were recorded (no `attempt_id` in their metadata).
     */
    @Modifying
    @Transactional
    @Query(
        value = "DELETE FROM chunks WHERE document_id = :documentId " +
            "AND (metadata ->> 'attempt_id') IS DISTINCT FROM :attemptId",
        nativeQuery = true,
    )
    fun deleteOfOtherRuns(documentId: UUID, attemptId: String): Int

    @Modifying
    @Transactional
    @Query("DELETE FROM Chunk c WHERE c.tenantId = :tenantId")
    fun deleteByTenantId(tenantId: String): Int
}
