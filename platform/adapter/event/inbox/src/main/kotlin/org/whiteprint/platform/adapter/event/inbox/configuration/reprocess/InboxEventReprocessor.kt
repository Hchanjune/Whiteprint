package org.whiteprint.platform.adapter.event.inbox.configuration.reprocess

import org.slf4j.LoggerFactory
import org.whiteprint.platform.core.messaging.inbox.EventInboxReprocessor
import org.whiteprint.platform.core.messaging.inbox.EventInboxStatus
import org.whiteprint.platform.core.messaging.inbox.EventInboxStore
import java.time.Instant

/** [EventInboxReprocessor] 구현 — 스토어의 조건부 갱신에 맡기고, 누가 무엇을 되돌렸는지 추적할 수 있게 INFO 로그를 남긴다. */
open class InboxEventReprocessor(
    private val inboxStore: EventInboxStore,
) : EventInboxReprocessor {

    private val logger = LoggerFactory.getLogger(javaClass)

    override fun reprocess(eventId: Long, includeFailed: Boolean): Boolean {
        val requeued = inboxStore.requeue(eventId, targetStatuses(includeFailed))
        logger.info(
            "Inbox reprocess — eventId={}, includeFailed={}, requeued={}",
            eventId, includeFailed, requeued,
        )
        return requeued
    }

    override fun reprocessAll(eventType: String, from: Instant, to: Instant, includeFailed: Boolean): Int {
        require(from.isBefore(to)) { "from must be before to: from=$from, to=$to" }
        val requeued = inboxStore.requeueAll(eventType, targetStatuses(includeFailed), from, to)
        logger.info(
            "Inbox reprocess — eventType={}, from={}, to={}, includeFailed={}, requeued={}",
            eventType, from, to, includeFailed, requeued,
        )
        return requeued
    }

    private fun targetStatuses(includeFailed: Boolean): Set<EventInboxStatus> =
        if (includeFailed) setOf(EventInboxStatus.DEAD, EventInboxStatus.FAILED) else setOf(EventInboxStatus.DEAD)

}
