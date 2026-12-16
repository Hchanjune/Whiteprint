package org.whiteprint.platform.core.messaging.outbox

interface EventOutboxStore {

    fun save(outbox: EventOutbox): EventOutbox

    /**
     * PENDING 을 최대 [limit] 건 PROCESSING 으로 잡아 돌려준다.
     * 돌려주는 값은 **잡은 뒤의 상태**다 — attemptCount 는 이번 시도를 포함한다(첫 시도 = 1).
     */
    fun claimPending(limit: Int): List<EventOutbox>

    fun markPublished(eventId: Long)

    fun markFailed(eventId: Long)

    fun resetStaleProcessing(olderThan: java.time.Instant): Int

    /**
     * 재시도 복귀 — FAILED 이면서 attempt_count 가 정확히 [attemptCount] 이고 마지막 시도(last_attempted_at)가
     * [attemptedBefore] 보다 이른 행을 PENDING 으로 되돌린다. 되돌린 건수를 돌려준다.
     *
     * 시도 횟수별로 대기 시간이 다르므로(백오프) 호출측(폴러)이 횟수마다 한 번씩 부른다.
     * 상한 이상 시도한 행은 호출측이 부르지 않으므로 FAILED 로 남는다.
     */
    fun requeueFailed(attemptCount: Int, attemptedBefore: java.time.Instant): Int

    /**
     * 정리(purge) — PUBLISHED 이고 occurred_at 이 [olderThan] 보다 이른 행을 최대 [limit] 건 지운다. 지운 건수를 돌려준다.
     * PENDING·PROCESSING·FAILED 는 건드리지 않는다(FAILED 는 재시도 대기 또는 재시도 소진 — 조사 근거).
     * 호출측(정리 스케줄러)이 반환값이 [limit] 이면 빌 때까지 반복한다 — 한 번에 대량 삭제하지 않기 위해서다.
     *
     * 기본 구현은 미지원 예외 — 플랫폼 스토어(JPA·Mongo·Reactive Mongo)는 모두 구현한다.
     */
    fun purgePublished(olderThan: java.time.Instant, limit: Int): Int =
        throw UnsupportedOperationException("${this::class.simpleName} does not support outbox purge.")

}