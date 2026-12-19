package org.whiteprint.platform.adapter.event.outbox.configuration.jpa.context

import io.github.hchanjune.omk.core.provider.CausationIdProvider
import io.github.hchanjune.omk.core.provider.TraceIdProvider
import io.github.hchanjune.omk.servlet.Operations
import org.whiteprint.platform.core.messaging.model.EventContext
import org.whiteprint.platform.core.messaging.outbox.EventContextProvider

/**
 * 서블릿 스택용 — 지금 스레드의 OMK 문맥([Operations])에서 추적 정보를 읽는다. 발행 한 건에 한 번만 읽는다.
 *
 * 스레드에 문맥이 없는 것은 정상 경로다(스케줄러 · 작업 풀 · 가상 스레드). 그때는 `Operations.context` 를 건드리지 않는다
 * (건드리면 OMK 가 읽을 때마다 임시 문맥을 만들고 WARN 을 남긴다). 대신 그 임시 문맥이 채우던 값과 같은 값을 직접 만든다:
 * traceId · causationId 는 [traceIdProvider] · [causationIdProvider] 로 새로 만들고(없으면 빈 문자열), issuer 는 빈 문자열.
 */
class OutboxEventContextProvider(
    private val traceIdProvider: TraceIdProvider? = null,
    private val causationIdProvider: CausationIdProvider? = null,
): EventContextProvider {

    override fun current(): EventContext {
        val context = if (Operations.hasContext) Operations.context else null
        if (context == null) {
            return EventContext(
                traceId = traceIdProvider?.provideTraceId() ?: "",
                causationId = causationIdProvider?.provideCausationId() ?: "",
                issuer = "",
                metadata = emptyMap(),
            )
        }
        return EventContext(
            traceId = context.traceId,
            causationId = context.causationId,
            issuer = context.issuer,
            metadata = emptyMap(),
        )
    }
}
