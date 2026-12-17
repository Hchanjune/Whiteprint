package org.whiteprint.platform.adapter.event.outbox.configuration.jpa.producer

import io.github.hchanjune.omk.core.annotations.ManagedRepository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.entity.EventOutboxEntity
import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.repository.JpaEventOutboxRepository
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStatus
import org.whiteprint.platform.core.messaging.outbox.EventOutbox
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStore
import java.time.Instant

@ManagedRepository
open class JpaEventOutboxStore(
    private val repository: JpaEventOutboxRepository
): EventOutboxStore {

    @Transactional(propagation = Propagation.MANDATORY)
    override fun save(outbox: EventOutbox): EventOutbox {
        val entity = EventOutboxEntity.from(outbox)
        repository.save(entity)
        return outbox
    }

    @Transactional
    override fun claimPending(limit: Int): List<EventOutbox> {
        val entities = repository.lockPending(limit)
        if (entities.isEmpty()) return emptyList()

        val ids = entities.map { it.eventId }
        val now = Instant.now()
        repository.bulkClaimProcess(ids, EventOutboxStatus.PROCESSING, now)
        // 벌크 갱신이 영속성 컨텍스트를 비워 엔티티는 분리 상태다 — 잡은 뒤의 값을 직접 맞춰 돌려준다.
        entities.forEach {
            it.status = EventOutboxStatus.PROCESSING
            it.attemptCount += 1
            it.lastAttemptedAt = now
        }
        return entities
    }

    @Transactional
    override fun markPublished(eventId: Long) {
        repository.updateStatus(eventId, EventOutboxStatus.PUBLISHED)
    }

    @Transactional
    override fun markFailed(eventId: Long) {
        repository.updateStatus(eventId, EventOutboxStatus.FAILED)
    }

    @Transactional
    override fun markDead(eventId: Long) {
        repository.updateStatus(eventId, EventOutboxStatus.DEAD)
    }

    @Transactional
    override fun markExhaustedDead(maxAttempts: Int): Int =
        repository.markExhaustedDead(
            failedStatus = EventOutboxStatus.FAILED,
            deadStatus = EventOutboxStatus.DEAD,
            maxAttempts = maxAttempts,
        )

    @Transactional
    override fun resetStaleProcessing(olderThan: Instant): Int {
        return repository.resetStaleProcessing(
            processingStatus = EventOutboxStatus.PROCESSING,
            newStatus = EventOutboxStatus.PENDING,
            olderThan = olderThan,
        )
    }

    @Transactional
    override fun requeueFailed(attemptCount: Int, attemptedBefore: Instant): Int {
        return repository.requeueFailed(
            failedStatus = EventOutboxStatus.FAILED,
            newStatus = EventOutboxStatus.PENDING,
            attemptCount = attemptCount,
            attemptedBefore = attemptedBefore,
        )
    }

    @Transactional
    override fun purgePublished(olderThan: Instant, limit: Int): Int =
        repository.deletePublishedBefore(olderThan, limit)

}