package org.whiteprint.platform.adapter.event.publisher.poller

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.whiteprint.platform.adapter.event.publisher.configuration.EventPublisherAutoConfigurationProperties.Retry
import org.whiteprint.platform.core.messaging.contract.EventEnveloper
import org.whiteprint.platform.core.messaging.model.EventEnvelope
import org.whiteprint.platform.core.messaging.model.event.EventScope
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStatus
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import org.whiteprint.platform.core.messaging.publisher.EventPublisher
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture

/** 아웃박스 폴러 — 전달 결과를 확인한 뒤에만 PUBLISHED, 실패는 FAILED, 재시도는 상한·백오프를 지킨다. */
class ScheduledEventPollerTest {

    private data class Row(
        override val eventId: Long,
        override val attemptCount: Int = 1,
        override val eventScope: EventScope = EventScope.EXTERNAL,
    ) : EventOutbox {
        override val traceId = "trace"
        override val causationId: String? = null
        override val occurredAt: Instant = Instant.EPOCH
        override val issuer = "issuer"
        override val producer = "producer"
        override val schemaVersion = "v1"
        override val partitionKey = 0L
        override val eventType = "user.created"
        override val payload = ByteArray(0)
        override val payloadJson = "{}"
        override val metadataJson = "{}"
        override val status = EventOutboxStatus.PROCESSING
        override val lastAttemptedAt: Instant? = null
    }

    /** [batches] 를 claim 호출마다 하나씩 내준다. 다 내주면 빈 목록이다. */
    private class RecordingStore(vararg batches: List<EventOutbox>) : EventOutboxStore {
        private val remaining = ArrayDeque(batches.toList())
        val published = mutableListOf<Long>()
        val failed = mutableListOf<Long>()
        val dead = mutableListOf<Long>()
        val requeueCalls = mutableListOf<Pair<Int, Instant>>()
        val exhaustedCalls = mutableListOf<Int>()
        var claimCalls = 0

        override fun save(outbox: EventOutbox): EventOutbox = outbox
        override fun claimPending(limit: Int): List<EventOutbox> {
            claimCalls++
            return remaining.removeFirstOrNull() ?: emptyList()
        }
        override fun markPublished(eventId: Long) { published += eventId }
        override fun markFailed(eventId: Long) { failed += eventId }
        override fun markDead(eventId: Long) { dead += eventId }
        override fun resetStaleProcessing(olderThan: Instant): Int = 0
        override fun requeueFailed(attemptCount: Int, attemptedBefore: Instant): Int {
            requeueCalls += attemptCount to attemptedBefore
            return 1
        }
        override fun markExhaustedDead(maxAttempts: Int): Int {
            exhaustedCalls += maxAttempts
            return 0
        }
    }

    private fun publisherOf(publish: (EventEnvelope) -> CompletableFuture<Void?>) = object : EventPublisher {
        override fun publish(envelope: EventEnvelope): CompletableFuture<Void?> = publish(envelope)
    }

    private fun enveloperOf(envelope: (EventOutbox) -> EventEnvelope) = object : EventEnveloper {
        override fun envelope(outbox: EventOutbox): EventEnvelope = envelope(outbox)
    }

    private val enveloper = enveloperOf { outbox ->
        EventEnvelope(
            eventId = outbox.eventId,
            traceId = outbox.traceId,
            causationId = outbox.causationId,
            occurredAt = outbox.occurredAt,
            issuer = outbox.issuer,
            producer = outbox.producer,
            schemaVersion = outbox.schemaVersion,
            partitionKey = outbox.partitionKey,
            eventScope = outbox.eventScope,
            eventType = outbox.eventType,
            payload = outbox.payload,
            metadata = outbox.metadataJson,
        )
    }

    private fun poller(
        store: EventOutboxStore,
        publisher: EventPublisher,
        publishTimeoutMillis: Long = 5_000L,
        retry: Retry = Retry(),
        enveloper: EventEnveloper = this.enveloper,
    ) = ScheduledEventPoller(
        outboxEventStore = store,
        eventEnveloper = enveloper,
        producer = publisher,
        publishTimeoutMillis = publishTimeoutMillis,
        retry = retry,
    )

    private val delivered: CompletableFuture<Void?> get() = CompletableFuture.completedFuture(null)

    @Test
    @DisplayName("전달이 확인된 이벤트만 PUBLISHED 가 된다")
    fun marksPublishedOnlyAfterConfirmedDelivery() {
        val store = RecordingStore(listOf(Row(1), Row(2)))

        val polled = poller(store, publisherOf { delivered }).pollOnce()

        assertEquals(2, polled)
        assertEquals(listOf(1L, 2L), store.published)
        assertTrue(store.failed.isEmpty())
    }

    @Test
    @DisplayName("브로커 전송이 실패한 이벤트는 PUBLISHED 가 아니라 FAILED 가 된다")
    fun marksFailedWhenDeliveryFails() {
        val store = RecordingStore(listOf(Row(1), Row(2), Row(3)))
        val publisher = publisherOf { envelope ->
            if (envelope.eventId == 2L) CompletableFuture.failedFuture(IllegalStateException("broker down")) else delivered
        }

        poller(store, publisher).pollOnce()

        assertEquals(listOf(1L, 3L), store.published)
        assertEquals(listOf(2L), store.failed)
    }

    @Test
    @DisplayName("기한까지 결과가 오지 않은 이벤트는 FAILED 가 된다 — 대기는 배치 전체에 한 번이다")
    fun marksFailedWhenResultDoesNotArriveInTime() {
        val store = RecordingStore(listOf(Row(1), Row(2), Row(3)))
        val publisher = publisherOf { envelope ->
            if (envelope.eventId == 3L) delivered else CompletableFuture()
        }

        val started = System.nanoTime()
        poller(store, publisher, publishTimeoutMillis = 300L).pollOnce()
        val elapsed = Duration.ofNanos(System.nanoTime() - started)

        assertEquals(listOf(3L), store.published)
        assertEquals(listOf(1L, 2L), store.failed)
        assertTrue(elapsed < Duration.ofMillis(550), "결과 없는 이벤트마다 따로 기다림: $elapsed")
    }

    @Test
    @DisplayName("내보낸 뒤에 도착한 결과도 반영한다 — 배치를 먼저 전부 내보내고 결과를 모아 기다린다")
    fun sendsWholeBatchBeforeWaiting() {
        val store = RecordingStore(listOf(Row(1), Row(2)))
        val sent = mutableListOf<Long>()
        val results = mutableMapOf<Long, CompletableFuture<Void?>>()
        val publisher = publisherOf { envelope ->
            sent += envelope.eventId
            CompletableFuture<Void?>().also { result ->
                results[envelope.eventId] = result
                // 마지막 이벤트까지 내보낸 뒤에야 브로커 응답이 온다 — 건마다 기다렸다면 1번에서 멈춘다.
                if (envelope.eventId == 2L) {
                    results.getValue(1L).complete(null)
                    result.completeExceptionally(IllegalStateException("broker rejected"))
                }
            }
        }

        poller(store, publisher).pollOnce()

        assertEquals(listOf(1L, 2L), sent)
        assertEquals(listOf(1L), store.published)
        assertEquals(listOf(2L), store.failed)
    }

    @Test
    @DisplayName("봉투 만들기·발행 호출이 던져도 그 이벤트만 FAILED 가 되고 나머지는 계속 나간다")
    fun isolatesSynchronousFailures() {
        val store = RecordingStore(listOf(Row(1), Row(2), Row(3)))
        val failingEnveloper = enveloperOf { outbox ->
            if (outbox.eventId == 1L) throw IllegalStateException("cannot envelope") else enveloper.envelope(outbox)
        }
        val publisher = publisherOf { envelope ->
            if (envelope.eventId == 2L) throw IllegalStateException("publisher threw") else delivered
        }

        poller(store, publisher, enveloper = failingEnveloper).pollOnce()

        assertEquals(listOf(3L), store.published)
        assertEquals(listOf(1L, 2L), store.failed)
    }

    @Test
    @DisplayName("내부 이벤트의 리스너 예외도 FAILED 가 된다")
    fun marksInternalEventFailedWhenListenerFails() {
        val store = RecordingStore(listOf(Row(1, eventScope = EventScope.INTERNAL)))

        poller(store, publisherOf { CompletableFuture.failedFuture(IllegalStateException("listener failed")) }).pollOnce()

        assertTrue(store.published.isEmpty())
        assertEquals(listOf(1L), store.failed)
    }

    @Test
    @DisplayName("잡은 것이 없으면 아무것도 하지 않는다")
    fun doesNothingWhenNothingClaimed() {
        val store = RecordingStore()

        assertEquals(0, poller(store, publisherOf { throw AssertionError("must not publish") }).pollOnce())
    }

    @Test
    @DisplayName("한 번의 실행은 잡을 것이 없을 때까지 배치를 이어서 돌린다 — 같은 키의 다음 이벤트가 다음 주기를 기다리지 않는다")
    fun drainsBatchesUntilNothingIsClaimed() {
        val store = RecordingStore(listOf(Row(1), Row(2)), listOf(Row(3)))
        val sent = mutableListOf<Long>()

        val polled = poller(store, publisherOf { envelope -> sent += envelope.eventId; delivered }).pollOnce()

        assertEquals(3, polled)
        assertEquals(listOf(1L, 2L, 3L), sent)
        assertEquals(listOf(1L, 2L, 3L), store.published)
        assertEquals(3, store.claimCalls, "빈 배치를 만나면 멈춘다")
    }

    @Test
    @DisplayName("재시도를 모두 쓴 이벤트는 FAILED 가 아니라 DEAD 로 끝난다 — 같은 키의 뒤 이벤트를 막지 않게")
    fun marksDeadWhenRetriesAreExhausted() {
        val store = RecordingStore(listOf(Row(1, attemptCount = 2), Row(2, attemptCount = 3)))
        val publisher = publisherOf { CompletableFuture.failedFuture(IllegalStateException("broker down")) }

        poller(store, publisher, retry = Retry(maxAttempts = 3)).pollOnce()

        assertEquals(listOf(1L), store.failed)
        assertEquals(listOf(2L), store.dead)
    }

    @Test
    @DisplayName("재시도 스케줄러는 재시도가 끝났는데 FAILED 로 남은 행을 DEAD 로 끝낸다")
    fun retrySchedulerMarksExhaustedFailedAsDead() {
        val store = RecordingStore()

        poller(store, publisherOf { delivered }, retry = Retry(maxAttempts = 4)).retryFailed()

        assertEquals(listOf(4), store.exhaustedCalls)
    }

    @Test
    @DisplayName("재시도 — 상한 미만으로 시도한 FAILED 만, 시도 횟수별 백오프(배수·최대값)로 되돌린다")
    fun requeuesFailedWithBackoffBelowMaxAttempts() {
        val store = RecordingStore()
        val retry = Retry(maxAttempts = 5, backoffMillis = 1_000L, backoffMultiplier = 2.0, maxBackoffMillis = 5_000L)

        val before = Instant.now()
        val requeued = poller(store, publisherOf { delivered }, retry = retry).retryFailed()
        val after = Instant.now()

        assertEquals(4, requeued)
        assertEquals(listOf(1, 2, 3, 4), store.requeueCalls.map { it.first }, "상한(5)에 닿은 행은 되돌리지 않는다")
        val expectedBackoffs = listOf(1_000L, 2_000L, 4_000L, 5_000L)
        store.requeueCalls.zip(expectedBackoffs).forEach { (call, backoff) ->
            val cutoff = call.second
            assertTrue(!cutoff.isBefore(before.minusMillis(backoff)) && !cutoff.isAfter(after.minusMillis(backoff))) {
                "attempt=${call.first} 의 기준 시각이 백오프 ${backoff}ms 와 다름: $cutoff"
            }
        }
    }

    @Test
    @DisplayName("재시도 — max-attempts 가 1 이면 되돌리지 않는다")
    fun doesNotRequeueWhenRetryDisabled() {
        val store = RecordingStore()

        assertEquals(0, poller(store, publisherOf { delivered }, retry = Retry(maxAttempts = 1)).retryFailed())
        assertTrue(store.requeueCalls.isEmpty())
    }

    @Test
    @DisplayName("잘못된 설정은 생성 시점에 거부한다")
    fun rejectsInvalidSettings() {
        val store = RecordingStore()
        val publisher = publisherOf { delivered }

        assertThrows<IllegalArgumentException> { poller(store, publisher, publishTimeoutMillis = 0L) }
        assertThrows<IllegalArgumentException> { poller(store, publisher, retry = Retry(maxAttempts = 0)) }
        assertThrows<IllegalArgumentException> { poller(store, publisher, retry = Retry(backoffMillis = 0L)) }
        assertThrows<IllegalArgumentException> { poller(store, publisher, retry = Retry(backoffMultiplier = 0.5)) }
        assertThrows<IllegalArgumentException> {
            poller(store, publisher, retry = Retry(backoffMillis = 10_000L, maxBackoffMillis = 1_000L))
        }
    }

}
