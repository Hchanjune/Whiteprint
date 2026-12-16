package org.whiteprint.platform.core.messaging.inbox

interface EventInboxStore {
    /**
     * 수신 기록 — 같은 eventId 의 행이 **없을 때만** 넣는다. 넣었으면 true.
     * 이미 있으면(브로커 재전달, 두 소비자의 동시 수신) 기존 행을 조금도 바꾸지 않고 false 를 돌려준다 —
     * 중복 수신은 정상 상황이라 예외가 아니다. 이 규칙이 eventId 중복 처리를 막는다.
     */
    fun saveIfAbsent(inbox: EventInbox): Boolean
    fun tryAcquire(eventId: Long): Boolean
    fun markCompleted(eventId: Long)
    fun markFailed(eventId: Long, error: String)
    fun markDead(eventId: Long)
    fun findById(eventId: Long): EventInbox?
    fun findAllByEventTypeAndStatus(eventType: String, status: EventInboxStatus, limit: Int): List<EventInbox>
    fun resetStaleProcessing(eventType: String, olderThan: java.time.Instant): Int

    /**
     * 하트비트 — 처리 중(PROCESSING)인 이벤트들의 last_attempted_at 을 현재 시각으로 갱신한다.
     * 살아있는 처리자는 주기적으로 이를 호출해 stale 판정(resetStaleProcessing)에서 제외되고,
     * 죽은 처리자의 이벤트만 타임스탬프가 오래되어 회수된다. PROCESSING 이 아닌 행은 건드리지 않는다.
     */
    fun touchProcessing(eventIds: List<Long>)

    /**
     * 재시도 복귀 — FAILED 인 이벤트를 RECEIVED 로 되돌린다(CAS: FAILED 일 때만).
     * 재시도 스케줄러가 backoff 경과 후 호출한다. 성공 시 true.
     */
    fun markReceivedForRetry(eventId: Long): Boolean

    /**
     * 재처리 복귀(단건) — [eventId] 의 상태가 [statuses] 중 하나일 때만 RECEIVED 로 되돌리고 attempt_count 를 0 으로 한다.
     * error_message 는 마지막 실패 기록으로 남긴다(다음 실패가 덮어쓴다). 되돌렸으면 true.
     */
    fun requeue(eventId: Long, statuses: Set<EventInboxStatus>): Boolean

    /**
     * 재처리 복귀(일괄) — [eventType] 이고 상태가 [statuses] 중 하나이며 마지막 시도(last_attempted_at)가
     * [attemptedFrom] 이상 [attemptedTo] 미만인 행을 [requeue] 와 같은 규칙으로 되돌린다. 되돌린 건수를 돌려준다.
     */
    fun requeueAll(
        eventType: String,
        statuses: Set<EventInboxStatus>,
        attemptedFrom: java.time.Instant,
        attemptedTo: java.time.Instant,
    ): Int

    // ---------- PARTITION_ORDERED (설계: adapter/event/inbox/partition-ordered-design.md) ----------

    /**
     * claim 후보 frontier 조회 — partition_key 당 가장 이른(event_id 오름차순) RECEIVED 1건씩,
     * 이미 PROCESSING/FAILED 이벤트를 가진 키는 제외하고, 전체를 최고령 순으로 최대 [limit]건 반환한다.
     *
     * 단순 `ORDER BY … LIMIT` 은 한 키의 백로그가 조회 윈도우를 침수시켜 다른 키를
     * 기아 상태로 만들므로, 공정성(FIFO)을 위해 frontier 방식이 필수다.
     * [limit] 은 호출측의 빈 워커 슬롯 수 × 2~3배를 권장한다(claim 경쟁 패배 흡수).
     */
    fun findClaimableFrontiers(eventType: String, limit: Int): List<EventInbox>

    /**
     * 파티션 키 게이트 claim — 아래를 원자적으로 수행한다:
     * 1. [partitionKey] 의 키 락 획득(스토어별: Postgres advisory lock / Mongo claim-lock 문서).
     *    실패 시(타 인스턴스가 같은 키를 claim 중) 즉시 false.
     * 2. 같은 키에 PROCESSING/FAILED 이벤트가 없는지 확인(게이트). 있으면 false.
     * 3. [eventId] 를 RECEIVED → PROCESSING 으로 마킹(attemptCount 증가).
     *
     * 키 락은 claim 순간만 유지되며, 처리 기간의 상호배제는 PROCESSING 상태가 담당한다.
     * FAILED 가 게이트에 포함되므로 실패 이벤트는 해당 키를 블로킹한다(순서 보장).
     */
    fun tryAcquireOrdered(eventId: Long, partitionKey: Long): Boolean

    /**
     * 정리(purge) — COMPLETED 이고 processed_at 이 [olderThan] 보다 이른 행을 최대 [limit] 건 지운다. 지운 건수를 돌려준다.
     * RECEIVED·PROCESSING·FAILED·DEAD 는 건드리지 않는다(DEAD 는 재처리 대상 — [EventInboxReprocessor]).
     *
     * ⚠ 인박스 행은 eventId 중복 수신 차단에도 쓰인다 — 보관 기간이 브로커 보관 기간(Kafka retention)보다 짧으면
     * 브로커가 재전달한 옛 이벤트를 새 이벤트로 받아 다시 처리한다. retention 을 브로커 보관보다 길게 둘 것.
     *
     * 기본 구현은 미지원 예외 — 플랫폼 스토어(JPA·Mongo·Reactive Mongo)는 모두 구현한다.
     */
    fun purgeCompleted(olderThan: java.time.Instant, limit: Int): Int =
        throw UnsupportedOperationException("${this::class.simpleName} does not support inbox purge.")
}