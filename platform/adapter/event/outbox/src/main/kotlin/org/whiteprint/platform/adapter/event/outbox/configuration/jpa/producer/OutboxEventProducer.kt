package org.whiteprint.platform.adapter.event.outbox.configuration.jpa.producer

import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.whiteprint.platform.core.messaging.model.Event
import org.whiteprint.platform.core.messaging.model.EventContext
import org.whiteprint.platform.core.messaging.outbox.EventContextProvider
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import org.whiteprint.platform.core.messaging.outbox.OutboxEventSerializer

/**
 * 호출자의 트랜잭션 안에서만 outbox 에 적는다(`MANDATORY`) — 도메인 변경과 이벤트가 같이 커밋되거나 같이 버려진다.
 * 트랜잭션 밖에서 부르면 예외다. 추적 정보를 직접 넘기는 [produce] (event, context) 도 같은 규칙이다.
 */
open class OutboxEventProducer(
    producer: String,
    outboxStore: EventOutboxStore,
    eventContextProvider: EventContextProvider,
    eventSerializer: OutboxEventSerializer,
): AbstractOutboxEventProducer(
    producer = producer,
    outboxStore = outboxStore,
    eventContextProvider = eventContextProvider,
    eventSerializer = eventSerializer,
) {

    @Transactional(propagation = Propagation.MANDATORY)
    override fun produce(event: Event) {
        write(event, currentContext())
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun produce(event: Event, context: EventContext) {
        write(event, context)
    }
}
