package org.whiteprint.platform.adapter.web.servlet.omk

import io.github.hchanjune.omk.servlet.Operations
import org.slf4j.LoggerFactory

/**
 * 5xx 로 응답하는 예외의 원인을 서버 로그에 남긴다 — 응답에는 고정 문구만 나가므로 원인은 여기서만 볼 수 있다.
 *
 * OMK 가 이미 잡은 예외면 남기지 않는다. 서블릿 OMK 는 `ExceptionCapturingResolver` 가 핸들러 예외를 컨텍스트에 기록하고,
 * 요청이 5xx 로 끝나면 그 예외(타입·메시지·원인·스택 일부)를 traceId 와 함께 failure 로그로 남긴다 — 여기서 또 찍으면 중복이다.
 * 컨텍스트가 없거나(OMK 필터 밖) 기록되지 않은 예외(capture 를 끈 경우 등)만 직접 남긴다.
 */
internal object ServerErrorLogger {

    private val logger = LoggerFactory.getLogger(ServerErrorLogger::class.java)

    fun logUnlessCaptured(exception: Throwable) {
        val context = if (Operations.hasContext) Operations.context else null
        if (context?.capturedException === exception) return
        logger.error("Server error response [traceId={}]", context?.traceId, exception)
    }
}
