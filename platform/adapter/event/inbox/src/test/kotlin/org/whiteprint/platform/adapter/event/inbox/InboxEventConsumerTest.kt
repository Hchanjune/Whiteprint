package org.whiteprint.platform.adapter.event.inbox

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.whiteprint.platform.adapter.event.inbox.configuration.jpa.consumer.InboxEventConsumer
import org.whiteprint.platform.core.messaging.contract.EnvelopeOpener
import org.whiteprint.platform.core.messaging.inbox.EventInbox
import org.whiteprint.platform.core.messaging.inbox.EventInboxStore
import org.whiteprint.platform.core.messaging.model.EventEnvelope
import org.whiteprint.platform.core.messaging.model.event.EventScope
import java.time.Instant

/** 수신 — 없을 때만 넣기를 스토어에 맡기고, 중복 수신은 예외 없이 끝낸다. */
class InboxEventConsumerTest {

    private val envelope = EventEnvelope(
        eventId = 1L,
        traceId = "trace",
        causationId = null,
        occurredAt = Instant.EPOCH,
        issuer = "issuer",
        producer = "producer",
        schemaVersion = "v1",
        partitionKey = 0L,
        eventScope = EventScope.EXTERNAL,
        eventType = "user.created",
        payload = ByteArray(0),
        metadata = "{}",
    )
    private val inbox = mock(EventInbox::class.java)
    private val store = mock(EventInboxStore::class.java)
    private val opener = object : EnvelopeOpener {
        override fun open(envelope: EventEnvelope): EventInbox = inbox
    }

    @Test
    @DisplayName("처음 받은 이벤트는 없을 때만 넣기로 기록한다")
    fun recordsNewEvent() {
        doReturn(true).`when`(store).saveIfAbsent(inbox)

        InboxEventConsumer(store, opener).consume(envelope)

        verify(store).saveIfAbsent(inbox)
        verifyNoMoreInteractions(store)
    }

    @Test
    @DisplayName("이미 받은 이벤트를 다시 받아도 정상 반환하고 기존 행에 손대지 않는다")
    fun ignoresDuplicateDelivery() {
        doReturn(false).`when`(store).saveIfAbsent(inbox)

        assertDoesNotThrow { InboxEventConsumer(store, opener).consume(envelope) }

        verify(store).saveIfAbsent(inbox)
        verifyNoMoreInteractions(store)
    }

}
