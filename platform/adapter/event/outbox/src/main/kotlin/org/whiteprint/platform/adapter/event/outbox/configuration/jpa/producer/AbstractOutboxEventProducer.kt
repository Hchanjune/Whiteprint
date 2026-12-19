package org.whiteprint.platform.adapter.event.outbox.configuration.jpa.producer

import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.entity.EventOutboxEntity
import org.whiteprint.platform.core.kernel.identifier.TsidGenerator
import org.whiteprint.platform.core.messaging.model.Event
import org.whiteprint.platform.core.messaging.model.EventContext
import org.whiteprint.platform.core.messaging.model.event.EventScope
import org.whiteprint.platform.core.messaging.model.event.PartitionedEvent
import org.whiteprint.platform.core.messaging.model.event.external.ExternalEvent
import org.whiteprint.platform.core.messaging.model.event.internal.InternalEvent
import org.whiteprint.platform.core.messaging.outbox.EventContextProvider
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStatus
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import org.whiteprint.platform.core.messaging.outbox.EventProducer
import org.whiteprint.platform.core.messaging.outbox.OutboxEventSerializer
import org.whiteprint.platform.core.messaging.policy.EventException
import org.whiteprint.platform.core.messaging.policy.EventPolicy
import java.time.Instant

/**
 * outbox 행을 만들어 적는 공통 부분. 트랜잭션 규칙은 구현 클래스가 정한다:
 * - [OutboxEventProducer] — 호출자의 트랜잭션 안에서만 적는다(`MANDATORY`)
 * - `ReactiveMongoOutboxEventProducer` — 트랜잭션 없이 적는다
 */
abstract class AbstractOutboxEventProducer(
    private val producer: String,
    private val outboxStore: EventOutboxStore,
    private val eventContextProvider: EventContextProvider,
    private val eventSerializer: OutboxEventSerializer,
): EventProducer {

    /** 지금 스레드의 문맥에서 읽은 추적 정보 — 발행 한 건에 한 번만 읽는다. */
    protected fun currentContext(): EventContext = eventContextProvider.current()

    protected fun write(event: Event, eventContext: EventContext) {
        val eventScope = when (event) {
            is InternalEvent -> EventScope.INTERNAL
            is ExternalEvent -> EventScope.EXTERNAL
            else -> throw EventException(EventPolicy.EVENT_SCOPE_NOT_DEFINED)
        }

        val partitionKey = when (event) {
            is PartitionedEvent -> event.partitionKey()
            else -> 0L
        }

        val entity = EventOutboxEntity(
            eventId = TsidGenerator.generate(),
            traceId = eventContext.traceId,
            causationId = eventContext.causationId,
            occurredAt = Instant.now(),
            issuer = eventContext.issuer,
            producer = producer,
            schemaVersion = event.schemaVersion,
            partitionKey = partitionKey,
            eventScope = eventScope,
            eventType = event.eventType,
            payload = eventSerializer.toByteArray(event),
            payloadJson = eventSerializer.toJson(event),
            metadataJson = eventSerializer.metadataToJson(eventContext.metadata),
            status = EventOutboxStatus.PENDING,
        )

        outboxStore.save(entity)
    }
}
