package org.whiteprint.platform.adapter.event.inbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.whiteprint.platform.adapter.event.inbox.configuration.reprocess.InboxEventReprocessor
import org.whiteprint.platform.core.messaging.inbox.EventInboxStatus
import org.whiteprint.platform.core.messaging.inbox.EventInboxStore
import java.time.Instant

/** 재처리 포트 — 기본 대상은 DEAD 만, 요청하면 FAILED 까지. 다른 상태는 스토어에 넘기지 않는다. */
class InboxEventReprocessorTest {

    private val store = mock(EventInboxStore::class.java)
    private val reprocessor = InboxEventReprocessor(store)

    private val deadOnly = setOf(EventInboxStatus.DEAD)
    private val deadAndFailed = setOf(EventInboxStatus.DEAD, EventInboxStatus.FAILED)
    private val from = Instant.parse("2026-01-01T00:00:00Z")
    private val to = Instant.parse("2026-01-02T00:00:00Z")

    @Test
    @DisplayName("단건 — 기본은 DEAD 만 되돌린다")
    fun reprocessesDeadOnlyByDefault() {
        doReturn(true).`when`(store).requeue(1L, deadOnly)

        assertTrue(reprocessor.reprocess(1L))
    }

    @Test
    @DisplayName("단건 — includeFailed 면 FAILED 도 대상이다")
    fun reprocessesFailedWhenRequested() {
        doReturn(true).`when`(store).requeue(1L, deadAndFailed)

        assertTrue(reprocessor.reprocess(1L, includeFailed = true))
    }

    @Test
    @DisplayName("단건 — 대상이 아니면 false")
    fun reportsWhenNothingRequeued() {
        doReturn(false).`when`(store).requeue(1L, deadOnly)

        assertFalse(reprocessor.reprocess(1L))
    }

    @Test
    @DisplayName("일괄 — 이벤트 타입과 기간을 그대로 넘기고 되돌린 건수를 돌려준다")
    fun reprocessesAllInPeriod() {
        doReturn(3).`when`(store).requeueAll("user.created", deadOnly, from, to)
        doReturn(5).`when`(store).requeueAll("user.created", deadAndFailed, from, to)

        assertEquals(3, reprocessor.reprocessAll("user.created", from, to))
        assertEquals(5, reprocessor.reprocessAll("user.created", from, to, includeFailed = true))
    }

    @Test
    @DisplayName("일괄 — 기간이 뒤집혀 있으면 거부한다")
    fun rejectsInvertedPeriod() {
        assertThrows<IllegalArgumentException> { reprocessor.reprocessAll("user.created", to, from) }
        verifyNoInteractions(store)
    }

}
