package org.whiteprint.platform.core.messaging.outbox

interface EventOutboxStore {

    fun save(outbox: EventOutbox): EventOutbox

    /**
     * PENDING 을 최대 [limit] 건 PROCESSING 으로 잡아 돌려준다.
     * 돌려주는 값은 **잡은 뒤의 상태**다 — attemptCount 는 이번 시도를 포함한다(첫 시도 = 1).
     *
     * **한 행은 한 호출자만 잡는다**(여러 인스턴스가 동시에 불러도 겹치지 않는다).
     *
     * **파티션 키별 순서 규칙** — 같은 partitionKey 안에서 eventId 가 더 작은 행이 아직 끝나지 않았으면
     * (PENDING·PROCESSING·FAILED) 그 행은 잡지 않는다. 그래서 한 키에서는 가장 앞선 행 하나만 잡히고,
     * 그 행이 PUBLISHED(또는 DEAD)가 된 뒤에야 다음 행이 잡힌다 — 인스턴스가 여럿이어도, 앞 행이 재시도 중이어도 같다.
     * 서로 다른 키는 서로 막지 않는다.
     *
     * 예외: partitionKey 가 [UNORDERED_PARTITION_KEY](0 — 키를 선언하지 않은 이벤트)인 행은 순서를 따지지 않고 잡는다.
     */
    fun claimPending(limit: Int): List<EventOutbox>

    fun markPublished(eventId: Long)

    fun markFailed(eventId: Long)

    /**
     * 재시도 소진 — 행을 DEAD 로 끝낸다. DEAD 는 같은 키의 뒤 이벤트를 막지 않는다.
     * 기본 구현은 [markFailed] — 순서 규칙이 없는 사용자 스토어의 하위호환용이다.
     */
    fun markDead(eventId: Long) = markFailed(eventId)

    /**
     * FAILED 이면서 attempt_count 가 [maxAttempts] 이상인 행을 DEAD 로 바꾼다. 바꾼 건수를 돌려준다.
     * 재시도가 끝났는데 FAILED 로 남은 행(예전 버전이 남긴 행, DEAD 표시가 실패한 행)이 키를 계속 막지 않게 한다.
     */
    fun markExhaustedDead(maxAttempts: Int): Int = 0

    fun resetStaleProcessing(olderThan: java.time.Instant): Int

    /**
     * 재시도 복귀 — FAILED 이면서 attempt_count 가 정확히 [attemptCount] 이고 마지막 시도(last_attempted_at)가
     * [attemptedBefore] 보다 이른 행을 PENDING 으로 되돌린다. 되돌린 건수를 돌려준다.
     *
     * 시도 횟수별로 대기 시간이 다르므로(백오프) 호출측(폴러)이 횟수마다 한 번씩 부른다.
     * 상한 이상 시도한 행은 호출측이 되돌리지 않고 [markDead]·[markExhaustedDead] 로 끝낸다.
     */
    fun requeueFailed(attemptCount: Int, attemptedBefore: java.time.Instant): Int

    /**
     * 정리(purge) — PUBLISHED 이고 occurred_at 이 [olderThan] 보다 이른 행을 최대 [limit] 건 지운다. 지운 건수를 돌려준다.
     * PENDING·PROCESSING·FAILED·DEAD 는 건드리지 않는다(FAILED 는 재시도 대기, DEAD 는 재시도 소진 — 조사 근거).
     * 호출측(정리 스케줄러)이 반환값이 [limit] 이면 빌 때까지 반복한다 — 한 번에 대량 삭제하지 않기 위해서다.
     *
     * 기본 구현은 미지원 예외 — 플랫폼 스토어(JPA·Mongo·Reactive Mongo)는 모두 구현한다.
     */
    fun purgePublished(olderThan: java.time.Instant, limit: Int): Int =
        throw UnsupportedOperationException("${this::class.simpleName} does not support outbox purge.")

    companion object {
        /** 키를 선언하지 않은 이벤트의 partitionKey — 이 값의 행끼리는 발행 순서를 보장하지 않는다. */
        const val UNORDERED_PARTITION_KEY: Long = 0L
    }

}
