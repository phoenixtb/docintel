package com.docintel.document.messaging

import com.docintel.document.config.StreamProperties
import com.docintel.document.repository.StreamInboxRepository
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/**
 * Makes an event's effect happen once, however often it is delivered.
 *
 * A key is recorded in the transaction of the effect: both commit or neither does. A repeat
 * finds the key and skips the effect. Without this a redelivered `files.available` would
 * register again a document that failed or was deleted since the first delivery.
 *
 * The key is the event's `id` when the entry has one ([keyOf]), so the same event published
 * twice by its producer (a retry after a timeout) is also applied once; otherwise the stream
 * entry id, which only recognises the same entry delivered again. A dead-lettered event was
 * never applied and is not remembered: replayed, with its `id` or without, it is processed.
 */
@Component
class StreamInbox(
    private val repository: StreamInboxRepository,
    private val transactions: TransactionTemplate,
    private val properties: StreamProperties,
    private val clock: Clock,
) {
    /**
     * Run [effect] unless [key] of [stream] was processed before. Returns false for a
     * repeat. An exception from [effect] rolls the record back with it, so the entry can be
     * tried again. The caller sets the tenant context first: the transaction opens here.
     */
    fun once(stream: String, key: String, effect: () -> Unit): Boolean =
        transactions.execute {
            if (repository.record(stream, key, clock.instant()) == 0) {
                false
            } else {
                effect()
                true
            }
        }!!

    companion object {
        /** What identifies the event of [record]: its envelope id, else the entry id. */
        fun keyOf(record: MapRecord<String, String, String>, envelope: EventEnvelope): String =
            envelope.id ?: record.id.value
    }

    /** Forget entries processed longer ago than the retention; they are no longer redelivered. */
    fun purge(): Int = repository.purgeOlderThan(clock.instant().minus(properties.inboxRetention))
}
