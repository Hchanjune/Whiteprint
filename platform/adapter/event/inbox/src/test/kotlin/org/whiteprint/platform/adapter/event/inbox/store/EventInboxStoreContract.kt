package org.whiteprint.platform.adapter.event.inbox.store

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.whiteprint.platform.adapter.event.inbox.configuration.jpa.entity.EventInboxEntity
import org.whiteprint.platform.core.messaging.inbox.EventInbox
import org.whiteprint.platform.core.messaging.inbox.EventInboxStatus
import org.whiteprint.platform.core.messaging.inbox.EventInboxStore
import org.whiteprint.platform.core.messaging.model.event.EventScope
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 인박스 스토어 공통 규칙 실측 — 없을 때만 넣기(중복 수신·동시 수신)와 재처리 복귀.
 * 스토어마다(JPA·Mongo·Reactive Mongo) 이 클래스를 이어받아 실제 DB 로 같은 시나리오를 돌린다.
 *
 * 테스트끼리 행이 섞이지 않게 eventId 와 eventType 을 테스트마다 새로 만든다(비우기 불필요).
 */
abstract class EventInboxStoreContract {

    protected abstract val store: EventInboxStore

    /** 저장된 행을 그대로 읽는다 — 스토어 구현에 따라 읽는 길이 다르다. */
    protected abstract fun find(eventId: Long): EventInbox?

    private val ids = AtomicLong(System.nanoTime())

    private fun nextId(): Long = ids.incrementAndGet()

    private fun newType(): String = "contract.${nextId()}"

    private fun received(
        eventId: Long,
        eventType: String = "contract.event",
        traceId: String = "trace",
        payloadJson: String = "{}",
    ) = EventInboxEntity(
        eventId = eventId,
        traceId = traceId,
        causationId = null,
        occurredAt = Instant.now().truncatedTo(ChronoUnit.MILLIS),
        issuer = "issuer",
        producer = "producer",
        schemaVersion = "v1",
        partitionKey = 42L,
        eventScope = EventScope.EXTERNAL,
        eventType = eventType,
        payload = byteArrayOf(1, 2, 3),
        payloadJson = payloadJson,
        metadataJson = "{}",
        status = EventInboxStatus.RECEIVED,
        receivedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS),
        processedAt = null,
        attemptCount = 0,
        lastAttemptedAt = null,
        errorMessage = null,
    )

    private fun dead(eventId: Long, eventType: String = "contract.event", error: String = "boom") {
        assertTrue(store.saveIfAbsent(received(eventId, eventType)))
        assertTrue(store.tryAcquire(eventId))
        store.markFailed(eventId, error)
        store.markDead(eventId)
    }

    private fun stored(eventId: Long): EventInbox = find(eventId) ?: throw AssertionError("행이 없음: $eventId")

    // ---------- 없을 때만 넣기 ----------

    @Test
    @DisplayName("처음 받은 이벤트는 그대로 들어간다(null 칸 포함)")
    fun insertsNewEvent() {
        val eventId = nextId()
        val inbox = received(eventId)

        assertTrue(store.saveIfAbsent(inbox))

        val row = stored(eventId)
        assertEquals(EventInboxStatus.RECEIVED, row.status)
        assertEquals(0, row.attemptCount)
        assertEquals("trace", row.traceId)
        assertNull(row.causationId)
        assertEquals(inbox.occurredAt, row.occurredAt)
        assertEquals(inbox.receivedAt, row.receivedAt)
        assertEquals(42L, row.partitionKey)
        assertEquals(EventScope.EXTERNAL, row.eventScope)
        assertArrayEquals(byteArrayOf(1, 2, 3), row.payload)
        assertNull(row.processedAt)
        assertNull(row.lastAttemptedAt)
        assertNull(row.errorMessage)
    }

    @Test
    @DisplayName("COMPLETED 인 이벤트를 다시 받아도 행이 바뀌지 않는다 — 다시 처리되지 않는다")
    fun redeliveryDoesNotOverwriteCompleted() {
        val eventId = nextId()
        store.saveIfAbsent(received(eventId))
        store.tryAcquire(eventId)
        store.markCompleted(eventId)

        assertFalse(store.saveIfAbsent(received(eventId, traceId = "redelivered", payloadJson = """{"redelivered":true}""")))

        val row = stored(eventId)
        assertEquals(EventInboxStatus.COMPLETED, row.status)
        assertEquals(1, row.attemptCount)
        assertNotNull(row.processedAt)
        assertEquals("trace", row.traceId)
        assertEquals("{}", row.payloadJson)
        assertFalse(store.tryAcquire(eventId), "재수신한 이벤트가 다시 claim 됨")
    }

    @Test
    @DisplayName("PROCESSING 인 이벤트를 다시 받아도 행이 바뀌지 않는다 — 처리 중인 것을 또 잡지 않는다")
    fun redeliveryDoesNotOverwriteProcessing() {
        val eventId = nextId()
        store.saveIfAbsent(received(eventId))
        store.tryAcquire(eventId)

        assertFalse(store.saveIfAbsent(received(eventId)))

        val row = stored(eventId)
        assertEquals(EventInboxStatus.PROCESSING, row.status)
        assertEquals(1, row.attemptCount)
        assertNotNull(row.lastAttemptedAt)
        assertFalse(store.tryAcquire(eventId), "처리 중인 이벤트가 다시 claim 됨")
    }

    @Test
    @DisplayName("DEAD 인 이벤트를 다시 받아도 행이 바뀌지 않는다 — 재시도 횟수·오류 기록이 남는다")
    fun redeliveryDoesNotOverwriteDead() {
        val eventId = nextId()
        dead(eventId, error = "boom")

        assertFalse(store.saveIfAbsent(received(eventId)))

        val row = stored(eventId)
        assertEquals(EventInboxStatus.DEAD, row.status)
        assertEquals(1, row.attemptCount)
        assertEquals("boom", row.errorMessage)
    }

    @Test
    @DisplayName("같은 이벤트를 여러 소비자가 동시에 넣어도 한 번만 들어가고 아무도 예외를 받지 않는다")
    fun concurrentInsertsOfSameEvent() {
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(20) { round ->
                val eventId = nextId()
                val barrier = CyclicBarrier(threads)
                val results = (1..threads).map {
                    pool.submit<Boolean> {
                        barrier.await(10, TimeUnit.SECONDS)
                        store.saveIfAbsent(received(eventId))
                    }
                }.map { it.get(30, TimeUnit.SECONDS) }

                assertEquals(1, results.count { it }, "round=$round: 넣기에 성공한 소비자 수")
                assertEquals(EventInboxStatus.RECEIVED, stored(eventId).status)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // ---------- 재처리 복귀 ----------

    @Test
    @DisplayName("단건 — DEAD 를 RECEIVED·시도 0 으로 되돌리고 마지막 오류 기록은 남긴다. 다시 claim 할 수 있다")
    fun requeuesDeadEvent() {
        val eventId = nextId()
        dead(eventId, error = "boom")

        assertTrue(store.requeue(eventId, setOf(EventInboxStatus.DEAD)))

        val row = stored(eventId)
        assertEquals(EventInboxStatus.RECEIVED, row.status)
        assertEquals(0, row.attemptCount)
        assertEquals("boom", row.errorMessage)
        assertTrue(store.tryAcquire(eventId))
        assertEquals(1, stored(eventId).attemptCount)
    }

    @Test
    @DisplayName("단건 — 대상 상태가 아니면(완료·처리 중·대기·없는 행) 아무것도 바꾸지 않는다")
    fun requeueLeavesOtherStatusesAlone() {
        val completed = nextId()
        store.saveIfAbsent(received(completed))
        store.tryAcquire(completed)
        store.markCompleted(completed)
        val processing = nextId()
        store.saveIfAbsent(received(processing))
        store.tryAcquire(processing)
        val waiting = nextId()
        store.saveIfAbsent(received(waiting))
        val failed = nextId()
        store.saveIfAbsent(received(failed))
        store.tryAcquire(failed)
        store.markFailed(failed, "boom")

        val deadOnly = setOf(EventInboxStatus.DEAD)
        assertFalse(store.requeue(completed, deadOnly))
        assertFalse(store.requeue(processing, deadOnly))
        assertFalse(store.requeue(waiting, deadOnly))
        assertFalse(store.requeue(failed, deadOnly))
        assertFalse(store.requeue(nextId(), deadOnly))
        assertFalse(store.requeue(failed, emptySet()))

        assertEquals(EventInboxStatus.COMPLETED, stored(completed).status)
        assertEquals(EventInboxStatus.PROCESSING, stored(processing).status)
        assertEquals(1, stored(processing).attemptCount)
        assertEquals(EventInboxStatus.FAILED, stored(failed).status)
        assertEquals(1, stored(failed).attemptCount)
    }

    @Test
    @DisplayName("단건 — FAILED 는 대상에 넣었을 때만 되돌린다")
    fun requeuesFailedOnlyWhenIncluded() {
        val eventId = nextId()
        store.saveIfAbsent(received(eventId))
        store.tryAcquire(eventId)
        store.markFailed(eventId, "boom")

        assertTrue(store.requeue(eventId, setOf(EventInboxStatus.DEAD, EventInboxStatus.FAILED)))

        val row = stored(eventId)
        assertEquals(EventInboxStatus.RECEIVED, row.status)
        assertEquals(0, row.attemptCount)
    }

    @Test
    @DisplayName("일괄 — 이벤트 타입·대상 상태·마지막 시도 시각 구간이 모두 맞는 행만 되돌린다")
    fun requeuesAllMatchingTypeStatusAndPeriod() {
        val type = newType()
        val otherType = newType()
        val before = Instant.now().minusSeconds(60)
        val deadA = nextId().also { dead(it, type) }
        val deadB = nextId().also { dead(it, type) }
        val deadOtherType = nextId().also { dead(it, otherType) }
        val failed = nextId().also {
            store.saveIfAbsent(received(it, type))
            store.tryAcquire(it)
            store.markFailed(it, "boom")
        }
        val completed = nextId().also {
            store.saveIfAbsent(received(it, type))
            store.tryAcquire(it)
            store.markCompleted(it)
        }
        val after = Instant.now().plusSeconds(60)
        val deadOnly = setOf(EventInboxStatus.DEAD)

        assertEquals(0, store.requeueAll(type, deadOnly, before.minusSeconds(3600), before), "구간 밖인데 되돌림")
        assertEquals(0, store.requeueAll(type, emptySet(), before, after))
        assertEquals(2, store.requeueAll(type, deadOnly, before, after))

        listOf(deadA, deadB).forEach {
            assertEquals(EventInboxStatus.RECEIVED, stored(it).status)
            assertEquals(0, stored(it).attemptCount)
        }
        assertEquals(EventInboxStatus.DEAD, stored(deadOtherType).status)
        assertEquals(EventInboxStatus.FAILED, stored(failed).status)
        assertEquals(EventInboxStatus.COMPLETED, stored(completed).status)

        assertEquals(1, store.requeueAll(type, setOf(EventInboxStatus.DEAD, EventInboxStatus.FAILED), before, after))
        assertEquals(EventInboxStatus.RECEIVED, stored(failed).status)
        assertEquals(EventInboxStatus.COMPLETED, stored(completed).status)
    }

}
