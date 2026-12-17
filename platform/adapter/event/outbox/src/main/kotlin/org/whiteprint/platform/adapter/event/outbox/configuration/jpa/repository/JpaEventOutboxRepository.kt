package org.whiteprint.platform.adapter.event.outbox.configuration.jpa.repository

import org.whiteprint.platform.adapter.event.outbox.configuration.jpa.entity.EventOutboxEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.whiteprint.platform.core.messaging.outbox.EventOutboxStatus
import java.time.Instant

@Repository
interface JpaEventOutboxRepository: JpaRepository<EventOutboxEntity, Long> {

    /**
     * 잡을 후보 — PENDING 중에서, 같은 partition_key 에 event_id 가 더 작은 "끝나지 않은"(PENDING·PROCESSING·FAILED) 행이
     * 없는 것만. 즉 키마다 가장 앞선 행 하나다(partition_key = 0 은 키 없음이라 순서를 따지지 않는다).
     *
     * 여러 인스턴스가 동시에 돌려도 안전한 이유: 앞 행이 끝나지 않은 어떤 상태로 보이든 뒤 행은 제외되고,
     * 앞 행이 PUBLISHED·DEAD 로 보인 뒤에만 뒤 행이 후보가 된다 — 조회 시점이 어긋나도 순서가 뒤집히지 않는다.
     * 같은 행은 FOR UPDATE SKIP LOCKED 로 한 인스턴스만 잡는다.
     *
     * NOT EXISTS 는 부분 인덱스 idx_event_outbox_unfinished_key_order(partition_key, event_id) 를 탄다.
     */
    @Query(
        value = """
        SELECT o.* FROM event_outbox o
        WHERE o.status = 'PENDING'
          AND (
              o.partition_key = 0
              OR NOT EXISTS (
                  SELECT 1 FROM event_outbox b
                  WHERE b.partition_key = o.partition_key
                    AND b.event_id < o.event_id
                    AND b.status IN ('PENDING', 'PROCESSING', 'FAILED')
              )
          )
        ORDER BY o.event_id ASC
        LIMIT :limit
        FOR UPDATE OF o SKIP LOCKED
    """,
        nativeQuery = true
    )
    fun lockPending(@Param("limit") limit: Int): List<EventOutboxEntity>

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
        value = """
            UPDATE EventOutboxEntity e
            SET e.status = :status,
                e.attemptCount = e.attemptCount + 1,
                e.lastAttemptedAt = :now
            WHERE e.eventId IN :eventIds
    """
    )
    fun bulkClaimProcess(
        @Param("eventIds") eventIds: List<Long>,
        @Param("status") status: EventOutboxStatus,
        @Param("now") now: Instant,
    ): Int

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
    UPDATE EventOutboxEntity entity
    SET entity.status = :status
    WHERE entity.eventId = :eventId
""")
    fun updateStatus(
        @Param("eventId") eventId: Long,
        @Param("status") status: EventOutboxStatus,
    ): Int

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE EventOutboxEntity e
        SET e.status = :newStatus
        WHERE e.status = :processingStatus
          AND e.lastAttemptedAt < :olderThan
    """)
    fun resetStaleProcessing(
        @Param("processingStatus") processingStatus: EventOutboxStatus,
        @Param("newStatus") newStatus: EventOutboxStatus,
        @Param("olderThan") olderThan: Instant,
    ): Int

    /** 재시도 복귀 — 해당 횟수만큼 시도한 FAILED 중 백오프가 지난 행을 PENDING 으로. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE EventOutboxEntity e
        SET e.status = :newStatus
        WHERE e.status = :failedStatus
          AND e.attemptCount = :attemptCount
          AND e.lastAttemptedAt < :attemptedBefore
    """)
    fun requeueFailed(
        @Param("failedStatus") failedStatus: EventOutboxStatus,
        @Param("newStatus") newStatus: EventOutboxStatus,
        @Param("attemptCount") attemptCount: Int,
        @Param("attemptedBefore") attemptedBefore: Instant,
    ): Int

    /** 재시도 소진 — FAILED 중 시도 횟수가 상한 이상인 행을 DEAD 로. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE EventOutboxEntity e
        SET e.status = :deadStatus
        WHERE e.status = :failedStatus
          AND e.attemptCount >= :maxAttempts
    """)
    fun markExhaustedDead(
        @Param("failedStatus") failedStatus: EventOutboxStatus,
        @Param("deadStatus") deadStatus: EventOutboxStatus,
        @Param("maxAttempts") maxAttempts: Int,
    ): Int

    /** 정리 — PUBLISHED 중 오래된 행을 최대 limit 건. 인덱스 (status, occurred_at) 를 탄다. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
        value = """
        DELETE FROM event_outbox
        WHERE event_id IN (
            SELECT event_id FROM event_outbox
            WHERE status = 'PUBLISHED' AND occurred_at < :olderThan
            LIMIT :limit
        )
    """,
        nativeQuery = true
    )
    fun deletePublishedBefore(
        @Param("olderThan") olderThan: Instant,
        @Param("limit") limit: Int,
    ): Int

}