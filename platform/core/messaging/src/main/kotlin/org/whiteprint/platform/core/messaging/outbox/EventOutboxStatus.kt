package org.whiteprint.platform.core.messaging.outbox

/**
 * 아웃박스 행의 상태.
 *
 * - 끝나지 않은 상태: [PENDING] · [PROCESSING] · [FAILED](재시도 대기) — 같은 파티션 키의 **뒤 이벤트를 막는다**.
 * - 끝난 상태: [PUBLISHED] · [DEAD](재시도 소진) — 뒤 이벤트를 막지 않는다.
 */
enum class EventOutboxStatus {
    PENDING,
    PROCESSING,
    PUBLISHED,
    /** 발행 실패 — 백오프 뒤 재시도 스케줄러가 PENDING 으로 되돌린다. */
    FAILED,
    /** 재시도를 모두 쓴 행. 자동으로는 다시 나가지 않고 정리(purge) 대상도 아니다 — 운영자가 직접 되돌린다. */
    DEAD,
}
