package com.docintel.document.repository

import com.docintel.document.entity.StreamInboxEntry
import com.docintel.document.entity.StreamInboxKey
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

interface StreamInboxRepository : JpaRepository<StreamInboxEntry, StreamInboxKey> {

    /**
     * Note that an entry is being processed. 1: first time; 0: already processed. A concurrent
     * second delivery waits on the primary key until the first transaction ends, then gets 0
     * (or 1, if the first rolled back). Only inside the transaction of the entry's effect.
     */
    @Modifying(flushAutomatically = true)
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(
        value = "INSERT INTO stream_inbox (stream, entry_id, processed_at) VALUES (:stream, :entryId, :at) " +
            "ON CONFLICT (stream, entry_id) DO NOTHING",
        nativeQuery = true,
    )
    fun record(@Param("stream") stream: String, @Param("entryId") entryId: String, @Param("at") at: Instant): Int

    @Modifying
    @Transactional
    @Query(value = "DELETE FROM stream_inbox WHERE processed_at < :cutoff", nativeQuery = true)
    fun purgeOlderThan(@Param("cutoff") cutoff: Instant): Int
}
