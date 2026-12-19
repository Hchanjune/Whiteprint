package org.whiteprint.platform.adapter.event.outbox.configuration.mongo.context

import io.github.hchanjune.omk.reactive.ReactiveOperations
import org.whiteprint.platform.core.messaging.model.EventContext
import org.whiteprint.platform.core.messaging.outbox.EventContextProvider

/**
 * 리액티브 스택용 — 서블릿 쪽 스레드 문맥(`omk.servlet.Operations`)은 읽지 않는다(리액티브 앱에서는 늘 비어 있다).
 *
 * `produce` 는 블로킹 호출이라 Reactor Context 에 닿지 못한다. 그래서 읽을 수 있는 것은 **스레드에 묶인** 리액티브 문맥뿐이다 —
 * 블로킹 진입점(`@ManagedEventHandler` · `@ManagedSchedule`) 안이거나 `managedContextElement()` 를 실은 코루틴 안일 때만 있다.
 * 없으면 조용히 빈 값을 돌려준다(예외 · 로그 없음).
 *
 * 요청 파이프라인에서 낸 이벤트에 요청의 추적 정보를 실으려면 호출자가 `EventProducer.produce(event, context)` 로 직접 넘긴다.
 */
class ReactiveOutboxEventContextProvider: EventContextProvider {

    override fun current(): EventContext {
        val context = ReactiveOperations.threadBoundContextOrNull()
        return EventContext(
            traceId = context?.traceId ?: "",
            causationId = context?.causationId ?: "",
            issuer = context?.issuer ?: "",
            metadata = emptyMap(),
        )
    }
}
