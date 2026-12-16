package com.docintel.document.config

import com.docintel.document.messaging.DocumentProgressConsumer
import com.docintel.document.messaging.StreamTopics
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Duration

class StreamPropertiesTest {

    @Test
    fun `defaults redeliver after a minute, five deliveries, ten entries per read`() {
        val defaults = StreamProperties()

        assertEquals(Duration.ofSeconds(60), defaults.redeliverAfter)
        assertEquals(5, defaults.maxDeliveries)
        assertEquals(10, defaults.readBatchSize)
        assertEquals(Duration.ofDays(7), defaults.inboxRetention)
    }

    @Test
    fun `a redelivery time short enough to overtake a working listener is refused`() {
        assertThrows(IllegalArgumentException::class.java) { StreamProperties(redeliverAfter = Duration.ofSeconds(1)) }
    }

    @Test
    fun `a reclaim interval of zero is refused`() {
        assertThrows(IllegalArgumentException::class.java) { StreamProperties(reclaimInterval = Duration.ZERO) }
    }

    @Test
    fun `an inbox retention shorter than an hour is refused`() {
        assertThrows(IllegalArgumentException::class.java) { StreamProperties(inboxRetention = Duration.ofMinutes(5)) }
    }

    @Test
    fun `an inbox that forgets an entry while it can still be redelivered is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            StreamProperties(redeliverAfter = Duration.ofHours(2), maxDeliveries = 5, inboxRetention = Duration.ofHours(3))
        }
    }

    @Test
    fun `progress is the one stream bound without redelivery`() {
        val starter = StreamConsumerStarter(
            container = mockk(), filesAvailableConsumer = mockk(), ingestionCompleteConsumer = mockk(),
            documentProgressConsumer = mockk<DocumentProgressConsumer>(), reclaimer = mockk(), inbox = mockk(),
            properties = StreamProperties(),
        )

        val redelivered = starter.bindings().associate { it.stream to it.redeliver }

        assertEquals(
            mapOf(
                StreamTopics.FILES_AVAILABLE to true,
                StreamTopics.INGESTION_COMPLETE to true,
                StreamTopics.DOCUMENTS_PROGRESS to false,
            ),
            redelivered,
        )
    }
}
