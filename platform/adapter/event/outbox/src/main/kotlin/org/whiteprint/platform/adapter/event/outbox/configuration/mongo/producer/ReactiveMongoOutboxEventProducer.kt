package org.whiteprint.platform.adapter.event.outbox.configuration.mongo.producer

import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.producer.AbstractOutboxEventProducer
import org.whiteprint.platform.core.messaging.model.Event
import org.whiteprint.platform.core.messaging.model.EventContext
import org.whiteprint.platform.core.messaging.outbox.EventContextProvider
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import org.whiteprint.platform.core.messaging.outbox.OutboxEventSerializer

/**
 * 리액티브 Mongo 구성의 producer — **트랜잭션 없이** 적는다(트랜잭션 어노테이션을 일부러 두지 않는다).
 *
 * [ReactiveMongoEventOutboxStore] 는 저장을 `block()` 으로 기다린다. `block()` 은 빈 Reactor Context 로 구독하므로
 * 호출자가 리액티브 트랜잭션 안에 있어도 그 트랜잭션에 들어가지 못하고, 스레드에 묶이는 트랜잭션도 이 스택에는 없다.
 * 그래서 이 구성의 outbox 행은 늘 따로 커밋된다 — 도메인 변경과 같은 트랜잭션으로 묶이지 않는다.
 *
 * JPA 구성의 `OutboxEventProducer`(`MANDATORY`)를 여기에 쓰면 TransactionManager 빈이 없을 때만 프록시가 걸리지 않아 동작하고,
 * 빈이 생기는 순간 발행마다 예외가 난다. 이 클래스는 TransactionManager 가 있든 없든 똑같이 적는다.
 */
class ReactiveMongoOutboxEventProducer(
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

    override fun produce(event: Event) {
        write(event, currentContext())
    }

    override fun produce(event: Event, context: EventContext) {
        write(event, context)
    }
}
