package org.whiteprint.platform.adapter.web.reactive.omk

import io.github.hchanjune.omk.core.context.ManagedContext
import org.slf4j.LoggerFactory

/**
 * 5xx 로 응답하는 예외의 원인을 서버 로그에 남긴다 — 응답에는 고정 문구만 나가므로 원인은 여기서만 볼 수 있다.
 *
 * OMK 가 이미 잡은 예외면 남기지 않는다. 리액티브 OMK 는 `@ManagedController` 에서 난 예외만 컨텍스트에 기록하고,
 * 요청이 5xx 로 끝나면 그 예외를 traceId 와 함께 failure 로그로 남긴다 — 여기서 또 찍으면 중복이다.
 * 그 밖(일반 컨트롤러·필터 등)에서 온 예외는 OMK 로그에 "HTTP 500" 만 남으므로 여기서 직접 남긴다.
 */
internal object ServerErrorLogger {

    private val logger = LoggerFactory.getLogger(ServerErrorLogger::class.java)

    fun logUnlessCaptured(context: ManagedContext?, exception: Throwable) {
        if (context?.capturedException === exception) return
        logger.error("Server error response [traceId={}]", context?.traceId, exception)
    }
}
