package org.whiteprint.platform.adapter.web.reactive.omk

import io.github.hchanjune.omk.core.OperationResult
import io.github.hchanjune.omk.core.context.ManagedContext
import io.github.hchanjune.omk.reactive.ReactiveOperations
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.reactor.ReactorContext
import org.springframework.http.ResponseEntity
import org.whiteprint.platform.core.kernel.identifier.TsidGenerator
import org.whiteprint.platform.core.kernel.model.ApiResponse
import org.whiteprint.platform.core.kernel.policy.exception.StandardException
import reactor.core.publisher.Mono

object ResponseEntityGenerator {

    suspend fun <RESULT : Any, RESPONSE : Any> generateFromOperation(
        operationResult: OperationResult<RESULT>,
        mapper: (RESULT) -> RESPONSE,
    ): ResponseEntity<ApiResponse<RESPONSE>> {
        val response = ApiResponse.success(
            id = operationResult.context.traceId,
            data = mapper(operationResult.data),
            traceId = operationResult.context.traceId,
            message = operationResult.context.message,
        )
        return ResponseEntity.ok(response)
    }

    fun <T> generateInstantData(data: T, message: String = ""): Mono<ResponseEntity<ApiResponse<T>>> =
        Mono.deferContextual { ctx ->
            val traceId = ctx.getOrEmpty<ManagedContext>(ReactiveOperations.CONTEXT_KEY).orElse(null)?.traceId
            val response = ApiResponse.success(
                id = TsidGenerator.generate().toString(),
                data = data,
                traceId = traceId,
                message = message,
            )
            Mono.just(ResponseEntity.ok(response))
        }

    suspend fun <T> generateInstantDataSuspend(data: T, message: String = ""): ResponseEntity<ApiResponse<T>> {
        val reactorCtx = currentCoroutineContext()[ReactorContext]?.context
        val traceId = reactorCtx?.getOrEmpty<ManagedContext>(ReactiveOperations.CONTEXT_KEY)?.orElse(null)?.traceId
        val response = ApiResponse.success(
            id = TsidGenerator.generate().toString(),
            data = data,
            traceId = traceId,
            message = message,
        )
        return ResponseEntity.ok(response)
    }

    fun generateFromHandledException(exception: StandardException): Mono<ResponseEntity<ApiResponse<Any?>>> =
        Mono.deferContextual { ctx ->
            val context = ctx.getOrEmpty<ManagedContext>(ReactiveOperations.CONTEXT_KEY).orElse(null)
            // 5xx 정책 예외는 응답에 고정 문구만 나간다(ApiResponse.error) — 상세 문구는 서버 로그로
            if (exception.status >= 500) ServerErrorLogger.logUnlessCaptured(context, exception)
            val response = ApiResponse.error(
                id = TsidGenerator.generate().toString(),
                traceId = context?.traceId,
                exception = exception,
            )
            Mono.just(ResponseEntity.status(exception.status).body(response))
        }
}
