package org.whiteprint.platform.adapter.event.outbox.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.entity.EventOutboxEntity
import org.whiteprint.platform.core.messaging.model.event.EventScope
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStatus
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import org.whiteprint.platform.adapter.event.publisher.configuration.EventPublisherAutoConfigurationProperties.Retry
import org.whiteprint.platform.adapter.event.publisher.poller.ScheduledEventPoller
import org.whiteprint.platform.core.messaging.contract.EventEnveloper
import org.whiteprint.platform.core.messaging.model.EventEnvelope
import org.whiteprint.platform.core.messaging.publisher.EventPublisher
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 아웃박스 스토어 공통 규칙 실측 — claim 이 돌려주는 값, FAILED 재시도 복귀, 파티션 키별 발행 순서(여러 인스턴스 동시 실행 포함).
 * 스토어마다(JPA·Mongo·Reactive Mongo) 이 클래스를 이어받아 실제 DB 로 같은 시나리오를 돌린다.
 *
 * claim 은 테이블 전체의 PENDING 을 잡으므로 구현 클래스가 테스트마다 테이블을 비운다.
 */
abstract class EventOutboxStoreContract {

    protected abstract val store: EventOutboxStore

    /** 저장된 행을 그대로 읽는다. */
    protected abstract fun find(eventId: Long): EventOutbox?

    /** 행 기록 — JPA 스토어는 호출자의 트랜잭션을 요구하므로 구현 클래스가 감쌀 수 있다. */
    protected open fun save(outbox: EventOutbox) {
        store.save(outbox)
    }

    private val ids = AtomicLong(System.nanoTime())

    private fun pending(partitionKey: Long = 0L): Long {
        val eventId = ids.incrementAndGet()
        save(
            EventOutboxEntity(
                eventId = eventId,
                traceId = "trace",
                causationId = null,
                occurredAt = Instant.now(),
                issuer = "issuer",
                producer = "producer",
                schemaVersion = "v1",
                partitionKey = partitionKey,
                eventScope = EventScope.EXTERNAL,
                eventType = "contract.event",
                payload = byteArrayOf(1),
                payloadJson = "{}",
                metadataJson = "{}",
                status = EventOutboxStatus.PENDING,
            )
        )
        return eventId
    }

    private fun stored(eventId: Long): EventOutbox = find(eventId) ?: throw AssertionError("행이 없음: $eventId")

    private val backoffElapsed: Instant get() = Instant.now().plusSeconds(60)
    private val backoffNotElapsed: Instant get() = Instant.now().minusSeconds(60)

    @Test
    @DisplayName("claim 은 잡은 뒤의 상태를 돌려준다 — PROCESSING, 이번 시도를 포함한 횟수")
    fun claimReturnsPostClaimState() {
        val eventId = pending()

        val claimed = store.claimPending(100).single()

        assertEquals(eventId, claimed.eventId)
        assertEquals(EventOutboxStatus.PROCESSING, claimed.status)
        assertEquals(1, claimed.attemptCount)
        assertNotNull(claimed.lastAttemptedAt)
        val row = stored(eventId)
        assertEquals(EventOutboxStatus.PROCESSING, row.status)
        assertEquals(1, row.attemptCount)
        assertTrue(store.claimPending(100).isEmpty(), "잡힌 행이 다시 잡힘")
    }

    @Test
    @DisplayName("FAILED 는 claim 되지 않는다 — 재시도 복귀 전까지 그대로 남는다")
    fun failedIsNotClaimedUntilRequeued() {
        val eventId = pending()
        store.claimPending(100)
        store.markFailed(eventId)

        assertTrue(store.claimPending(100).isEmpty())
        assertEquals(EventOutboxStatus.FAILED, stored(eventId).status)
    }

    @Test
    @DisplayName("재시도 복귀 — 백오프가 지난 FAILED 를 PENDING 으로 되돌리고, 다시 잡으면 횟수가 이어진다")
    fun requeuesFailedAfterBackoff() {
        val eventId = pending()
        store.claimPending(100)
        store.markFailed(eventId)

        assertEquals(1, store.requeueFailed(attemptCount = 1, attemptedBefore = backoffElapsed))

        assertEquals(EventOutboxStatus.PENDING, stored(eventId).status)
        val reclaimed = store.claimPending(100).single()
        assertEquals(eventId, reclaimed.eventId)
        assertEquals(2, reclaimed.attemptCount)
        assertEquals(2, stored(eventId).attemptCount)
    }

    @Test
    @DisplayName("재시도 복귀 — 백오프가 지나지 않았거나 시도 횟수가 다른 FAILED 는 그대로 둔다")
    fun leavesFailedWithinBackoffOrOtherAttemptCount() {
        val eventId = pending()
        store.claimPending(100)
        store.markFailed(eventId)

        assertEquals(0, store.requeueFailed(attemptCount = 1, attemptedBefore = backoffNotElapsed))
        assertEquals(0, store.requeueFailed(attemptCount = 2, attemptedBefore = backoffElapsed))

        assertEquals(EventOutboxStatus.FAILED, stored(eventId).status)
        assertEquals(1, stored(eventId).attemptCount)
    }

    @Test
    @DisplayName("재시도 복귀 — FAILED 가 아닌 행(발행 완료·처리 중·대기)은 건드리지 않는다")
    fun leavesOtherStatusesAlone() {
        val published = pending()
        val processing = pending()
        store.claimPending(100)
        store.markPublished(published)
        val waiting = pending()

        assertEquals(0, store.requeueFailed(attemptCount = 0, attemptedBefore = backoffElapsed))
        assertEquals(0, store.requeueFailed(attemptCount = 1, attemptedBefore = backoffElapsed))

        assertEquals(EventOutboxStatus.PUBLISHED, stored(published).status)
        assertEquals(EventOutboxStatus.PROCESSING, stored(processing).status)
        assertEquals(EventOutboxStatus.PENDING, stored(waiting).status)
    }

    // ───────────── 파티션 키별 순서 ─────────────

    private fun claimedIds(limit: Int = 100): List<Long> = store.claimPending(limit).map { it.eventId }

    @Test
    @DisplayName("순서 — 한 키에서는 가장 앞선 행 하나만 잡히고, 그 행이 PUBLISHED 된 뒤에야 다음 행이 잡힌다. 다른 키는 함께 잡힌다")
    fun claimsOnlyHeadPerKey() {
        val a1 = pending(partitionKey = 7)
        val a2 = pending(partitionKey = 7)
        val b1 = pending(partitionKey = 8)
        val a3 = pending(partitionKey = 7)

        assertEquals(listOf(a1, b1), claimedIds())
        assertTrue(claimedIds().isEmpty(), "앞 행이 PROCESSING 인데 뒤 행이 잡힘")

        store.markPublished(a1)
        assertEquals(listOf(a2), claimedIds())
        store.markPublished(a2)
        assertEquals(listOf(a3), claimedIds())
    }

    @Test
    @DisplayName("순서 — 앞 행이 FAILED(재시도 대기)인 동안 같은 키의 뒤 행은 잡히지 않고, 재시도로 앞 행이 나간 뒤에 잡힌다")
    fun failedHeadBlocksItsKeyUntilPublished() {
        val first = pending(partitionKey = 7)
        val second = pending(partitionKey = 7)
        val other = pending(partitionKey = 8)
        assertEquals(listOf(first, other), claimedIds())
        store.markFailed(first)
        store.markPublished(other)

        assertTrue(claimedIds().isEmpty(), "앞 행이 FAILED 인데 뒤 행이 잡힘")

        assertEquals(1, store.requeueFailed(attemptCount = 1, attemptedBefore = backoffElapsed))
        assertEquals(listOf(first), claimedIds(), "재시도 복귀한 앞 행이 먼저다")
        store.markPublished(first)
        assertEquals(listOf(second), claimedIds())
    }

    @Test
    @DisplayName("순서 — DEAD(재시도 소진)는 키를 막지 않는다. 재시도가 끝난 FAILED 는 markExhaustedDead 가 DEAD 로 끝낸다")
    fun deadDoesNotBlockItsKey() {
        val dead = pending(partitionKey = 7)
        val next = pending(partitionKey = 7)
        val exhausted = pending(partitionKey = 8)
        val afterExhausted = pending(partitionKey = 8)
        assertEquals(listOf(dead, exhausted), claimedIds())
        store.markDead(dead)
        store.markFailed(exhausted)

        assertEquals(listOf(next), claimedIds(), "DEAD 뒤의 행은 나간다")
        assertEquals(EventOutboxStatus.DEAD, stored(dead).status)

        assertEquals(0, store.markExhaustedDead(maxAttempts = 2), "시도가 남은 FAILED 는 그대로다")
        assertTrue(claimedIds().isEmpty())
        assertEquals(1, store.markExhaustedDead(maxAttempts = 1))
        assertEquals(EventOutboxStatus.DEAD, stored(exhausted).status)
        assertEquals(listOf(afterExhausted), claimedIds())
        assertEquals(0, store.requeueFailed(attemptCount = 1, attemptedBefore = backoffElapsed), "DEAD 는 재시도 대상이 아니다")
    }

    @Test
    @DisplayName("순서 — 잡은 인스턴스가 죽어 PROCESSING 으로 남은 행도 키를 막고, stale 복구 뒤에는 그 행이 먼저 잡힌다")
    fun staleProcessingKeepsOrder() {
        val first = pending(partitionKey = 7)
        val second = pending(partitionKey = 7)
        assertEquals(listOf(first), claimedIds())

        assertTrue(claimedIds().isEmpty())
        assertEquals(1, store.resetStaleProcessing(Instant.now().plusSeconds(60)))

        assertEquals(listOf(first), claimedIds())
        assertEquals(2, stored(first).attemptCount)
        assertEquals(EventOutboxStatus.PENDING, stored(second).status)
    }

    @Test
    @DisplayName("순서 — 키가 없는 이벤트(partitionKey = 0)는 순서를 따지지 않는다. 한 번에 여러 건이 잡히고 실패한 행이 뒤를 막지 않는다")
    fun unorderedKeyIsNotGated() {
        val first = pending()
        val second = pending()
        assertEquals(listOf(first, second), claimedIds())
        store.markFailed(first)

        val third = pending()
        assertEquals(listOf(third), claimedIds())
    }

    @Test
    @DisplayName("순서 — limit 은 서로 다른 키의 선두로 채워진다. 한 키의 대기열이 다른 키를 밀어내지 않는다")
    fun limitIsFilledWithHeadsOfDifferentKeys() {
        val hot = (1..5).map { pending(partitionKey = 7) }
        val b = pending(partitionKey = 8)
        val c = pending(partitionKey = 9)

        assertEquals(listOf(hot.first(), b), claimedIds(limit = 2))
        assertEquals(listOf(c), claimedIds(limit = 2))
    }

    @Test
    @DisplayName("동시 실행 — 여러 인스턴스가 동시에 잡아도 한 행은 한 번만 잡히고, 같은 키는 한 번에 한 건씩 순서대로 잡힌다")
    fun concurrentClaimsNeverOverlapAndKeepKeyOrder() {
        val keys = (1L..6L).toList()
        val expected = keys.associateWith { mutableListOf<Long>() }
        repeat(15) { keys.forEach { key -> expected.getValue(key) += pending(partitionKey = key) } }
        val unordered = (1..20).map { pending() }
        val total = keys.size * 15 + unordered.size

        val claimedOrder = ConcurrentHashMap<Long, MutableList<Long>>()
        val inFlight = ConcurrentHashMap<Long, AtomicInteger>()
        val claimCounts = ConcurrentHashMap<Long, AtomicInteger>()
        val done = AtomicInteger()
        val violation = AtomicReference<String>()
        val workers = 4
        val pool = Executors.newFixedThreadPool(workers)
        val start = CountDownLatch(1)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        try {
            val futures = (1..workers).map {
                pool.submit {
                    start.await()
                    while (done.get() < total && System.nanoTime() < deadline && violation.get() == null) {
                        val claimed = store.claimPending(5)
                        claimed.forEach { row ->
                            if (claimCounts.computeIfAbsent(row.eventId) { AtomicInteger() }.incrementAndGet() > 1) {
                                violation.compareAndSet(null, "두 번 잡힘: ${row.eventId}")
                            }
                            if (row.partitionKey != 0L) {
                                if (inFlight.computeIfAbsent(row.partitionKey) { AtomicInteger() }.incrementAndGet() > 1) {
                                    violation.compareAndSet(null, "같은 키가 동시에 잡힘: key=${row.partitionKey}")
                                }
                                claimedOrder.computeIfAbsent(row.partitionKey) { Collections.synchronizedList(mutableListOf()) } += row.eventId
                            }
                        }
                        Thread.sleep(2)
                        claimed.forEach { row ->
                            if (row.partitionKey != 0L) inFlight.getValue(row.partitionKey).decrementAndGet()
                            store.markPublished(row.eventId)
                            done.incrementAndGet()
                        }
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(90, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(null, violation.get())
        assertEquals(total, done.get(), "시간 안에 다 잡히지 않음")
        keys.forEach { key -> assertEquals(expected.getValue(key), claimedOrder[key]?.toList(), "key=$key 의 잡힌 순서") }
        unordered.forEach { assertEquals(EventOutboxStatus.PUBLISHED, stored(it).status) }
    }

    // ───────────── 폴러 두 대(= 인스턴스 둘) + 실제 스토어 ─────────────

    /** 발행 대역 — 시도와 성공을 순서대로 기록하고, 정해진 이벤트를 정해진 횟수만큼 실패시킨다. 결과는 조금 늦게 비동기로 온다. */
    private class RecordingPublisher(private val failures: Map<Long, Int> = emptyMap()) : EventPublisher {
        val attempts: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        val delivered: MutableList<Pair<Long, Long>> = Collections.synchronizedList(mutableListOf())
        val maxInFlight = AtomicInteger()
        val sameKeyOverlap = AtomicReference<String>()
        private val inFlight = AtomicInteger()
        private val inFlightByKey = ConcurrentHashMap<Long, AtomicInteger>()
        private val failed = ConcurrentHashMap<Long, AtomicInteger>()
        private val broker = Executors.newScheduledThreadPool(4)

        override fun publish(envelope: EventEnvelope): CompletableFuture<Void?> {
            attempts += envelope.eventId
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            val keyed = envelope.partitionKey != 0L
            if (keyed && inFlightByKey.computeIfAbsent(envelope.partitionKey) { AtomicInteger() }.incrementAndGet() > 1) {
                sameKeyOverlap.compareAndSet(null, "같은 키가 동시에 발행 중: key=${envelope.partitionKey}")
            }
            val result = CompletableFuture<Void?>()
            broker.schedule({
                inFlight.decrementAndGet()
                if (keyed) inFlightByKey.getValue(envelope.partitionKey).decrementAndGet()
                val failedSoFar = failed.computeIfAbsent(envelope.eventId) { AtomicInteger() }
                if (failedSoFar.get() < (failures[envelope.eventId] ?: 0)) {
                    failedSoFar.incrementAndGet()
                    result.completeExceptionally(IllegalStateException("broker rejected ${envelope.eventId}"))
                } else {
                    delivered += envelope.partitionKey to envelope.eventId
                    result.complete(null)
                }
            }, 3, TimeUnit.MILLISECONDS)
            return result
        }

        fun deliveredOf(partitionKey: Long): List<Long> =
            synchronized(delivered) { delivered.filter { it.first == partitionKey }.map { it.second } }

        fun close() {
            broker.shutdownNow()
        }
    }

    private val enveloper = object : EventEnveloper {
        override fun envelope(outbox: EventOutbox): EventEnvelope = EventEnvelope(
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

    private fun poller(publisher: EventPublisher, maxAttempts: Int) = ScheduledEventPoller(
        outboxEventStore = store,
        eventEnveloper = enveloper,
        producer = publisher,
        publishTimeoutMillis = 10_000L,
        retry = Retry(maxAttempts = maxAttempts, backoffMillis = 1L, backoffMultiplier = 1.0, maxBackoffMillis = 1L),
    )

    /** 폴러 [instances] 대를 각자 스레드에서 돌린다(폴 + 재시도 복귀) — [until] 이 참이 되거나 시간이 다할 때까지. */
    private fun runPollers(publisher: EventPublisher, instances: Int, maxAttempts: Int, until: () -> Boolean) {
        val pool = Executors.newFixedThreadPool(instances)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        try {
            val futures = (1..instances).map {
                val poller = poller(publisher, maxAttempts)
                pool.submit {
                    while (!until() && System.nanoTime() < deadline) {
                        poller.pollOnce()
                        poller.retryFailed()
                        Thread.sleep(2)
                    }
                }
            }
            futures.forEach { it.get(90, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("폴러 두 대 — 같은 키의 이벤트는 실패·재시도가 끼어도 순서대로 발행되고, 다른 키는 한 배치에서 함께 나간다")
    fun twoPollersPublishEachKeyInOrder() {
        val keys = (11L..16L).toList()
        val expected = keys.associateWith { mutableListOf<Long>() }
        repeat(10) { keys.forEach { key -> expected.getValue(key) += pending(partitionKey = key) } }
        // 키마다 중간의 한 건은 두 번 실패한 뒤 성공한다 — 그 사이 같은 키의 뒤 이벤트가 먼저 나가면 안 된다.
        val failures = keys.associate { key -> expected.getValue(key)[3] to 2 }
        val total = keys.size * 10
        val publisher = RecordingPublisher(failures)

        try {
            runPollers(publisher, instances = 2, maxAttempts = 5) { publisher.delivered.size >= total }
        } finally {
            publisher.close()
        }

        assertEquals(null, publisher.sameKeyOverlap.get())
        keys.forEach { key -> assertEquals(expected.getValue(key), publisher.deliveredOf(key), "key=$key 의 발행 순서") }
        expected.values.flatten().forEach { assertEquals(EventOutboxStatus.PUBLISHED, stored(it).status) }
        failures.keys.forEach { assertEquals(3, stored(it).attemptCount) }
        assertTrue(publisher.maxInFlight.get() > 1, "서로 다른 키가 함께 나가지 않음: maxInFlight=${publisher.maxInFlight.get()}")
    }

    @Test
    @DisplayName("폴러 두 대 — 재시도를 모두 쓴 이벤트는 DEAD 로 끝나고, 그 뒤에야 같은 키의 다음 이벤트가 나간다")
    fun deadEventReleasesItsKeyAfterRetriesAreExhausted() {
        val poison = pending(partitionKey = 21)
        val next = pending(partitionKey = 21)
        val other = pending(partitionKey = 22)
        val publisher = RecordingPublisher(failures = mapOf(poison to Int.MAX_VALUE))

        try {
            runPollers(publisher, instances = 2, maxAttempts = 3) { publisher.delivered.size >= 2 }
        } finally {
            publisher.close()
        }

        assertEquals(EventOutboxStatus.DEAD, stored(poison).status)
        assertEquals(3, stored(poison).attemptCount)
        assertEquals(EventOutboxStatus.PUBLISHED, stored(next).status)
        assertEquals(EventOutboxStatus.PUBLISHED, stored(other).status)
        val attempts = synchronized(publisher.attempts) { publisher.attempts.toList() }
        assertEquals(3, attempts.count { it == poison })
        assertTrue(attempts.indexOf(next) > attempts.lastIndexOf(poison), "앞 이벤트의 재시도가 끝나기 전에 뒤 이벤트가 나감: $attempts")
    }

}
