package org.whiteprint.platform.infra.messaging.kafka.provider

import org.springframework.context.ApplicationEventPublisher
import org.springframework.kafka.core.KafkaTemplate
import org.whiteprint.platform.core.messaging.model.event.EventScope
import org.whiteprint.platform.core.messaging.model.EventEnvelope
import org.whiteprint.platform.core.messaging.contract.TopicResolver
import org.whiteprint.platform.core.messaging.publisher.EventPublisher
import java.util.concurrent.CompletableFuture

class KafkaEventPublisher(
    private val topicResolver: TopicResolver,
    private val kafkaTemplate: KafkaTemplate<Long, EventEnvelope>,
    private val eventPublisher: ApplicationEventPublisher
): EventPublisher {

    override fun publish(envelope: EventEnvelope): CompletableFuture<Void?> =
        try {
            when (envelope.eventScope) {
                EventScope.INTERNAL -> sendInternal(envelope)
                EventScope.EXTERNAL -> sendExternal(envelope)
            }
        } catch (exception: Exception) {
            CompletableFuture.failedFuture(exception)
        }

    /** 브로커 ack 가 오면 완료, 전송이 최종 실패하면(재시도 소진·전송 시간 초과) 예외로 완료된다. */
    private fun sendExternal(envelope: EventEnvelope): CompletableFuture<Void?> =
        kafkaTemplate.send(
            topicResolver.resolve(envelope),
            envelope.partitionKey,
            envelope
        ).thenAccept { }

    /** 리스너를 이 스레드에서 차례로 부른다 — 리스너 예외는 그대로 실패 결과가 된다. */
    private fun sendInternal(envelope: EventEnvelope): CompletableFuture<Void?> {
        eventPublisher.publishEvent(envelope)
        return CompletableFuture.completedFuture(null)
    }

}
