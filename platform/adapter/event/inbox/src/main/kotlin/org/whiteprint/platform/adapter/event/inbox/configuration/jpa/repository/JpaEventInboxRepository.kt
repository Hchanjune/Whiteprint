package org.whiteprint.platform.adapter.event.inbox.configuration.jpa.repository

import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import org.whiteprint.platform.adapter.event.inbox.configuration.jpa.entity.EventInboxEntity
import org.whiteprint.platform.core.messaging.inbox.EventInboxStatus
import java.time.Instant

@Repository
interface JpaEventInboxRepository: JpaRepository<EventInboxEntity, Long> {

    /** 수신 기록 — event_id 가 없을 때만 넣는다. 이미 있으면 0건(기존 행은 그대로). */
    @Modifying
    @Query(value = """
        INSERT INTO event_inbox (
            event_id, trace_id, causation_id, occurred_at, issuer, producer, schema_version,
            partition_key, event_scope, event_type, payload, payload_json, metadata_json,
            status, received_at, processed_at, attempt_count, last_attempted_at, error_message
        ) VALUES (
            :eventId, :traceId, :causationId, :occurredAt, :issuer, :producer, :schemaVersion,
            :partitionKey, :eventScope, :eventType, :payload, :payloadJson, :metadataJson,
            :status, :receivedAt, :processedAt, :attemptCount, :lastAttemptedAt, :errorMessage
        )
        ON CONFLICT (event_id) DO NOTHING
    """, nativeQuery = true)
    fun insertIfAbsent(
        eventId: Long,
        traceId: String,
        causationId: String?,
        occurredAt: Instant,
        issuer: String,
        producer: String,
        schemaVersion: String,
        partitionKey: Long,
        eventScope: String,
        eventType: String,
        payload: ByteArray,
        payloadJson: String,
        metadataJson: String,
        status: String,
        receivedAt: Instant,
        processedAt: Instant?,
        attemptCount: Int,
        lastAttemptedAt: Instant?,
        errorMessage: String?,
    ): Int

    fun findAllByTraceId(traceId: String): List<EventInboxEntity>

    fun findAllByCausationId(causationId: String): List<EventInboxEntity>

    fun findAllByEventTypeAndStatus(
        eventType: String,
        status: EventInboxStatus,
        pageable: Pageable,
    ): List<EventInboxEntity>

    @Modifying
    @Query("""
        UPDATE EventInboxEntity e 
        SET e.status = :newStatus, 
            e.attemptCount = e.attemptCount + 1,
            e.lastAttemptedAt = :now
        WHERE e.eventId = :eventId 
          AND e.status = :expectedStatus
    """)
    fun tryAcquire(
        eventId: Long,
        expectedStatus: EventInboxStatus,
        newStatus: EventInboxStatus,
        now: Instant,
    ): Int

    @Modifying
    @Query("""
        UPDATE EventInboxEntity e 
        SET e.status = :status,
            e.processedAt = :now
        WHERE e.eventId = :eventId
    """)
    fun updateCompleted(
        eventId: Long,
        status: EventInboxStatus,
        now: Instant,
    ): Int

    @Modifying
    @Query("""
        UPDATE EventInboxEntity e 
        SET e.status = :status,
            e.errorMessage = :error,
            e.lastAttemptedAt = :now
        WHERE e.eventId = :eventId
    """)
    fun updateFailed(
        eventId: Long,
        status: EventInboxStatus,
        error: String,
        now: Instant,
    ): Int

    @Modifying
    @Query("""
        UPDATE EventInboxEntity e
        SET e.status = :status,
            e.lastAttemptedAt = :now
        WHERE e.eventId = :eventId
    """)
    fun updateDead(
        eventId: Long,
        status: EventInboxStatus,
        now: Instant,
    ): Int

    @Modifying
    @Query("""
        UPDATE EventInboxEntity e
        SET e.status = :newStatus
        WHERE e.eventType = :eventType
          AND e.status = :processingStatus
          AND e.lastAttemptedAt < :olderThan
    """)
    fun resetStaleProcessing(
        eventType: String,
        processingStatus: EventInboxStatus,
        newStatus: EventInboxStatus,
        olderThan: Instant,
    ): Int

    // ---------- PARTITION_ORDERED (Postgres 전용, partition-ordered-design.md) ----------

    /**
     * 파티션 키 advisory lock (트랜잭션 스코프 — 커밋/롤백 시 자동 해제).
     * claim 단계의 키 단위 상호배제 전용: 같은 키의 서로 다른 두 이벤트를
     * 두 인스턴스가 동시에 claim 하는 레이스를 막는다.
     */
    @Query(value = "SELECT pg_try_advisory_xact_lock(:partitionKey)", nativeQuery = true)
    fun tryAdvisoryXactLock(partitionKey: Long): Boolean

    /**
     * 키 게이트 claim — 같은 키에 PROCESSING/FAILED/DEAD 가 없을 때만 RECEIVED → PROCESSING.
     * FAILED(재시도 대기)·DEAD(재시도 소진) 포함이 순서 보장의 핵심: 실패 이벤트가 키를 블로킹한다.
     * 반드시 [tryAdvisoryXactLock] 획득 후 같은 트랜잭션에서 호출할 것.
     */
    @Modifying
    @Query(value = """
        UPDATE event_inbox
        SET status = 'PROCESSING',
            attempt_count = attempt_count + 1,
            last_attempted_at = :now
        WHERE event_id = :eventId
          AND status = 'RECEIVED'
          AND NOT EXISTS (
              SELECT 1 FROM event_inbox b
              WHERE b.partition_key = :partitionKey
                AND b.status IN ('PROCESSING', 'FAILED', 'DEAD')
          )
    """, nativeQuery = true)
    fun tryAcquireOrdered(
        eventId: Long,
        partitionKey: Long,
        now: Instant,
    ): Int

    /**
     * claim 후보 frontier — 키당 최선두(event_id 최소) RECEIVED 1건씩,
     * PROCESSING/FAILED/DEAD 를 가진 키는 제외, 최고령 순으로 최대 :limit 건.
     * DISTINCT ON 으로 키당 1건만 뽑아 한 키의 백로그가 조회 윈도우를
     * 침수시키는 기아를 방지한다(공정성 필수 요건).
     */
    @Query(value = """
        SELECT f.* FROM (
            SELECT DISTINCT ON (partition_key) *
            FROM event_inbox
            WHERE event_type = :eventType
              AND status = 'RECEIVED'
            ORDER BY partition_key, event_id
        ) f
        WHERE NOT EXISTS (
            SELECT 1 FROM event_inbox b
            WHERE b.partition_key = f.partition_key
              AND b.status IN ('PROCESSING', 'FAILED', 'DEAD')
        )
        ORDER BY f.event_id
        LIMIT :limit
    """, nativeQuery = true)
    fun findClaimableFrontiers(
        eventType: String,
        limit: Int,
    ): List<EventInboxEntity>

    /** 하트비트 — 처리 중인 이벤트들의 last_attempted_at 갱신 (PROCESSING 만). */
    @Modifying
    @Query("""
        UPDATE EventInboxEntity e
        SET e.lastAttemptedAt = :now
        WHERE e.eventId IN :eventIds
          AND e.status = :processingStatus
    """)
    fun touchProcessing(
        eventIds: List<Long>,
        processingStatus: EventInboxStatus,
        now: Instant,
    ): Int

    /** 재시도 복귀 CAS — FAILED 일 때만 RECEIVED 로. */
    @Modifying
    @Query("""
        UPDATE EventInboxEntity e
        SET e.status = :newStatus
        WHERE e.eventId = :eventId
          AND e.status = :expectedStatus
    """)
    fun updateStatusIf(
        eventId: Long,
        expectedStatus: EventInboxStatus,
        newStatus: EventInboxStatus,
    ): Int

    /** 재처리 복귀(단건) — 대상 상태일 때만 RECEIVED 로, 시도 횟수는 0 으로. */
    @Modifying
    @Query("""
        UPDATE EventInboxEntity e
        SET e.status = :newStatus,
            e.attemptCount = 0
        WHERE e.eventId = :eventId
          AND e.status IN :statuses
    """)
    fun requeue(
        eventId: Long,
        statuses: Collection<EventInboxStatus>,
        newStatus: EventInboxStatus,
    ): Int

    /** 재처리 복귀(일괄) — 이벤트 타입 + 마지막 시도 시각 구간. */
    @Modifying
    @Query("""
        UPDATE EventInboxEntity e
        SET e.status = :newStatus,
            e.attemptCount = 0
        WHERE e.eventType = :eventType
          AND e.status IN :statuses
          AND e.lastAttemptedAt >= :attemptedFrom
          AND e.lastAttemptedAt < :attemptedTo
    """)
    fun requeueAll(
        eventType: String,
        statuses: Collection<EventInboxStatus>,
        newStatus: EventInboxStatus,
        attemptedFrom: Instant,
        attemptedTo: Instant,
    ): Int

    /** 정리 — COMPLETED 중 오래된 행을 최대 limit 건. 인덱스 (status, processed_at) 를 탄다. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
        value = """
        DELETE FROM event_inbox
        WHERE event_id IN (
            SELECT event_id FROM event_inbox
            WHERE status = 'COMPLETED' AND processed_at < :olderThan
            LIMIT :limit
        )
    """,
        nativeQuery = true
    )
    fun deleteCompletedBefore(
        @org.springframework.data.repository.query.Param("olderThan") olderThan: Instant,
        @org.springframework.data.repository.query.Param("limit") limit: Int,
    ): Int

}
