package org.whiteprint.platform.adapter.event.outbox.configuration.mongo.context

import org.whiteprint.platform.core.messaging.model.EventContext
import org.whiteprint.platform.core.messaging.outbox.EventContextProvider

/** 읽을 문맥이 없는 구성용(리액티브 OMK 가 클래스패스에 없을 때) — 늘 빈 값. 추적 정보는 호출자가 직접 넘긴 것만 실린다. */
class EmptyOutboxEventContextProvider: EventContextProvider {

    override fun current(): EventContext =
        EventContext(traceId = "", causationId = "", issuer = "", metadata = emptyMap())
}
