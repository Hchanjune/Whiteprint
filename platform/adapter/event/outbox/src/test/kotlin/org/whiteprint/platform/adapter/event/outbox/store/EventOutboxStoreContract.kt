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
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * 아웃박스 스토어 공통 규칙 실측 — claim 이 돌려주는 값과 FAILED 재시도 복귀.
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

    private fun pending(): Long {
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
                partitionKey = 0L,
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

}
