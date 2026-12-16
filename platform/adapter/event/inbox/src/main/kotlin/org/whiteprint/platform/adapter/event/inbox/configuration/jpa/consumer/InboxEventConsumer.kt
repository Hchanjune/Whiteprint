package org.whiteprint.platform.adapter.event.inbox.configuration.jpa.consumer

import io.github.hchanjune.omk.core.annotations.ManagedEventHandler
import org.slf4j.LoggerFactory
import org.whiteprint.platform.core.messaging.contract.EnvelopeOpener
import org.whiteprint.platform.core.messaging.inbox.EventConsumer
import org.whiteprint.platform.core.messaging.inbox.EventInboxStore
import org.whiteprint.platform.core.messaging.model.EventEnvelope

open class InboxEventConsumer(
    private val inboxStore: EventInboxStore,
    private val envelopeOpener: EnvelopeOpener,
): EventConsumer {

    private val logger = LoggerFactory.getLogger(javaClass)

    // EventEnvelope carries traceId/causationId/issuer/eventType as plain fields,
    // which the aspect extracts by reflection — the producer-side trace continues here.
    @ManagedEventHandler
    override fun consume(eventEnvelope: EventEnvelope) {
        val inbox = envelopeOpener.open(eventEnvelope)
        if (!inboxStore.saveIfAbsent(inbox)) {
            // 재전달(리밸런스 등)·동시 수신은 정상 상황이다 — 이미 받은 행을 그대로 둔다.
            logger.debug(
                "Duplicate inbox event ignored — eventType={}, eventId={}",
                inbox.eventType, inbox.eventId,
            )
        }
    }

}