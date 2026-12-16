package com.docintel.document.messaging

import com.docintel.document.config.StreamProperties
import com.docintel.document.repository.StreamInboxRepository
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/**
 * Makes a stream entry's effect happen once, however often the entry is delivered.
 *
 * The entry's id is recorded in the transaction of its effect: both commit or neither does. A
 * repeat finds the id and skips the effect. Without this a redelivered `files.available` would
 * register again a document that failed or was deleted since the first delivery.
 *
 * It recognises the same entry, not the same payload published twice: a replayed dead letter is
 * a new entry and is processed.
 */
@Component
class StreamInbox(
    private val repository: StreamInboxRepository,
    private val transactions: TransactionTemplate,
    private val properties: StreamProperties,
    private val clock: Clock,
) {
    /**
     * Run [effect] unless [entryId] of [stream] was processed before. Returns false for a
     * repeat. An exception from [effect] rolls the record back with it, so the entry can be
     * tried again. The caller sets the tenant context first: the transaction opens here.
     */
    fun once(stream: String, entryId: RecordId, effect: () -> Unit): Boolean =
        transactions.execute {
            if (repository.record(stream, entryId.value, clock.instant()) == 0) {
                false
            } else {
                effect()
                true
            }
        }!!

    /** Forget entries processed longer ago than the retention; they are no longer redelivered. */
    fun purge(): Int = repository.purgeOlderThan(clock.instant().minus(properties.inboxRetention))
}
