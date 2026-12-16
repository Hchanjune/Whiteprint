package org.whiteprint.platform.infra.messaging.kafka.provider

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.context.ApplicationEventPublisher
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.whiteprint.platform.core.messaging.contract.TopicResolver
import org.whiteprint.platform.core.messaging.model.EventEnvelope
import org.whiteprint.platform.core.messaging.model.event.EventScope
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/** 발행 결과 전파 — 브로커·리스너의 실패가 돌려준 future 에 그대로 실리는지. 브로커 없이 목으로 본다. */
class KafkaEventPublisherTest {

    private val topic = "wp.user.created.v1"

    @Suppress("UNCHECKED_CAST")
    private val kafkaTemplate = mock(KafkaTemplate::class.java) as KafkaTemplate<Long, EventEnvelope>
    private val applicationEventPublisher = mock(ApplicationEventPublisher::class.java)
    private fun resolverOf(resolve: (EventEnvelope) -> String) = object : TopicResolver {
        override fun resolve(envelope: EventEnvelope): String = resolve(envelope)
    }

    private val topicResolver = resolverOf { topic }

    private fun publisher(resolver: TopicResolver = topicResolver) =
        KafkaEventPublisher(resolver, kafkaTemplate, applicationEventPublisher)

    private fun envelope(scope: EventScope) = EventEnvelope(
        eventId = 1L,
        traceId = "trace",
        causationId = null,
        occurredAt = Instant.EPOCH,
        issuer = "issuer",
        producer = "producer",
        schemaVersion = "v1",
        partitionKey = 7L,
        eventScope = scope,
        eventType = "user.created",
        payload = ByteArray(0),
        metadata = "{}",
    )

    private fun brokerSend(envelope: EventEnvelope): CompletableFuture<SendResult<Long, EventEnvelope>> {
        val sending = CompletableFuture<SendResult<Long, EventEnvelope>>()
        doReturn(sending).`when`(kafkaTemplate).send(topic, 7L, envelope)
        return sending
    }

    private fun failureOf(result: CompletableFuture<Void?>): Throwable? =
        try {
            result.get()
            null
        } catch (exception: ExecutionException) {
            exception.cause
        }

    @Test
    @DisplayName("외부 이벤트 — 브로커 ack 전에는 끝나지 않고, ack 가 오면 정상 완료된다")
    fun externalCompletesOnlyAfterBrokerAck() {
        val envelope = envelope(EventScope.EXTERNAL)
        val sending = brokerSend(envelope)

        val result = publisher().publish(envelope)

        assertFalse(result.isDone, "ack 전인데 결과가 확정됨")
        @Suppress("UNCHECKED_CAST")
        sending.complete(mock(SendResult::class.java) as SendResult<Long, EventEnvelope>)
        assertTrue(result.isDone && !result.isCompletedExceptionally)
        verifyNoInteractions(applicationEventPublisher)
    }

    @Test
    @DisplayName("외부 이벤트 — 브로커 전송이 최종 실패하면 결과도 실패다")
    fun externalFailsWhenBrokerSendFails() {
        val envelope = envelope(EventScope.EXTERNAL)
        val sending = brokerSend(envelope)
        val brokerError = IllegalStateException("broker down")

        val result = publisher().publish(envelope)
        sending.completeExceptionally(brokerError)

        assertTrue(result.isCompletedExceptionally)
        assertSame(brokerError, generateSequence(failureOf(result)) { it.cause }.last())
    }

    @Test
    @DisplayName("외부 이벤트 — 토픽을 못 찾으면 던지지 않고 실패한 결과를 돌려준다")
    fun externalTopicResolutionFailureBecomesFailedResult() {
        val resolveError = IllegalArgumentException("topic not configured")

        val result = publisher(resolverOf { throw resolveError }).publish(envelope(EventScope.EXTERNAL))

        assertSame(resolveError, failureOf(result))
        verifyNoInteractions(kafkaTemplate)
    }

    @Test
    @DisplayName("외부 이벤트 — send 호출 자체가 던져도 실패한 결과로 돌려준다")
    fun externalSynchronousSendFailureBecomesFailedResult() {
        val envelope = envelope(EventScope.EXTERNAL)
        val sendError = IllegalStateException("metadata timeout")
        doThrow(sendError).`when`(kafkaTemplate).send(topic, 7L, envelope)

        val result = publisher().publish(envelope)

        assertSame(sendError, failureOf(result))
    }

    @Test
    @DisplayName("내부 이벤트 — 리스너가 예외 없이 끝나면 정상 완료, Kafka 는 쓰지 않는다")
    fun internalCompletesWhenListenersSucceed() {
        val envelope = envelope(EventScope.INTERNAL)

        val result = publisher().publish(envelope)

        assertTrue(result.isDone && !result.isCompletedExceptionally)
        verify(applicationEventPublisher).publishEvent(envelope)
        verifyNoInteractions(kafkaTemplate)
    }

    @Test
    @DisplayName("내부 이벤트 — 리스너 예외는 실패한 결과가 된다")
    fun internalListenerFailureBecomesFailedResult() {
        val envelope = envelope(EventScope.INTERNAL)
        val listenerError = IllegalStateException("listener failed")
        doThrow(listenerError).`when`(applicationEventPublisher).publishEvent(envelope)

        val result = publisher().publish(envelope)

        assertSame(listenerError, failureOf(result))
    }

}
