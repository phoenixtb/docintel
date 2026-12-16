package com.docintel.document.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import java.io.Serializable
import java.time.Instant

/** Key of [StreamInboxEntry]: the stream and the entry's id in it. */
data class StreamInboxKey(val stream: String = "", val entryId: String = "") : Serializable

/**
 * A stream entry whose effect has committed (table `stream_inbox`). Rows are written with the
 * statement in [com.docintel.document.repository.StreamInboxRepository], never through `save`.
 */
@Entity
@Table(name = "stream_inbox")
@IdClass(StreamInboxKey::class)
class StreamInboxEntry(
    @Id
    @Column(name = "stream", nullable = false, length = 100)
    val stream: String,

    @Id
    @Column(name = "entry_id", nullable = false, length = 64)
    val entryId: String,

    @Column(name = "processed_at", nullable = false)
    val processedAt: Instant,
)
