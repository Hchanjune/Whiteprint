package org.whiteprint.platform.core.messaging.model

/**
 * 이벤트 봉투에 실리는 추적 정보 — 누가(issuer) 어떤 흐름(traceId · causationId)에서 낸 이벤트인지.
 *
 * 보통은 `EventContextProvider` 가 지금 스레드의 요청 문맥에서 만들어 준다.
 * 요청 문맥이 없는 스레드(리액티브 파이프라인에서 넘겨받은 스레드 · 작업 풀)에서 낼 때는
 * 호출자가 직접 만들어 `EventProducer.produce(event, context)` 로 넘긴다.
 */
data class EventContext(
    val traceId: String,
    val causationId: String,
    val issuer: String,
    val metadata: Map<String, String> = emptyMap(),
)
