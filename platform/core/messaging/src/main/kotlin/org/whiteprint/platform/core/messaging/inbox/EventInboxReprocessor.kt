package org.whiteprint.platform.core.messaging.inbox

import java.time.Instant

/**
 * 인박스 재처리 포트 — 재시도가 소진돼 DEAD 로 끝난 이벤트를 다시 RECEIVED 로 되돌려 핸들러가 처음부터 처리하게 한다.
 *
 * - 되돌릴 때 attempt_count 는 0 이 된다(재시도 횟수를 처음부터 다시 쓴다). error_message 는 마지막 실패 기록으로 남는다.
 * - 기본 대상은 DEAD 만이다. `includeFailed = true` 면 재시도 대기 중(FAILED)인 행도 백오프를 기다리지 않고 바로 되돌린다.
 * - 그 밖의 상태(RECEIVED·PROCESSING·COMPLETED)는 건드리지 않는다 — 완료된 이벤트를 다시 돌리지 않는다.
 * - 원인을 고친 뒤에 부를 것. 재처리 안전성(멱등)은 핸들러 몫이다.
 *
 * 플랫폼은 이 빈만 제공한다. 운영자가 부를 엔드포인트(어드민 컨트롤러 등)와 그 권한 검사는 서비스가 만든다.
 */
interface EventInboxReprocessor {

    /** 단건 — 되돌렸으면 true. 행이 없거나 대상 상태가 아니면 false. */
    fun reprocess(eventId: Long, includeFailed: Boolean = false): Boolean

    /**
     * 일괄 — [eventType] 이면서 마지막 실패 시각(last_attempted_at)이 [from] 이상 [to] 미만인 행을 되돌린다.
     * 되돌린 건수를 돌려준다.
     */
    fun reprocessAll(eventType: String, from: Instant, to: Instant, includeFailed: Boolean = false): Int

}
