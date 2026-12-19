package org.whiteprint.platform.core.messaging.outbox

import org.whiteprint.platform.core.messaging.model.Event
import org.whiteprint.platform.core.messaging.model.EventContext

interface EventProducer {

    fun produceAllFrom(recorder: EventRecorder) {
        this.produceAll(recorder.pullEvents())
    }

    /**
     * 이벤트를 낸다. 봉투의 추적 정보(traceId · causationId · issuer)는 지금 스레드의 문맥에서 읽는다
     * ([EventContextProvider]).
     */
    fun produce(event: Event)

    /**
     * 이벤트를 내되 봉투의 추적 정보를 [context] 로 정한다 — 스레드의 문맥은 읽지 않는다([context] 가 늘 우선한다).
     *
     * 요청 문맥이 스레드에 없는 곳에서 쓴다: 리액티브 파이프라인에서 다른 스레드로 넘긴 발행, 작업 풀 · 가상 스레드에서의 발행.
     * 넘기기 전에 요청의 값을 [EventContext] 로 옮겨 담아 두었다가 여기로 넘긴다.
     *
     * 기본 구현은 [context] 를 버리고 [produce] 로 넘긴다 — 이 메서드가 없던 때의 구현체가 그대로 컴파일되게 하기 위해서다.
     * 플랫폼의 outbox 구현은 모두 [context] 를 싣는다.
     */
    fun produce(event: Event, context: EventContext) {
        produce(event)
    }

    fun produceAll(events: Collection<Event>) {
        events.forEach { produce(it) }
    }

    /** [events] 를 모두 같은 [context] 로 낸다 — [produce] (event, context) 참고. */
    fun produceAll(events: Collection<Event>, context: EventContext) {
        events.forEach { produce(it, context) }
    }

}
