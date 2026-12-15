package org.whiteprint.platform.core.kernel.model

import org.whiteprint.platform.core.kernel.policy.exception.StandardException
import java.time.Instant

data class ApiResponse<out T>(
    val id: String,
    val isSuccess: Boolean,
    val message: String,
    val data: T,
    val timestamp: Instant,
    val traceId: String,
) {

    companion object {

        const val SERVER_ERROR_MESSAGE = "Internal Server Error"

        fun <T> success(
            id: String?,
            data: T,
            traceId: String?,
            message: String
        ): ApiResponse<T> {
            return ApiResponse(
                id = id?: "-",
                isSuccess = true,
                message = message,
                data = data,
                timestamp = Instant.now(),
                traceId = traceId?: "-",
            )
        }

        fun error(
            id: String?,
            data: Any? = null,
            traceId: String?,
            exception: Exception
        ): ApiResponse<Any?> {
            val message = if (exception is StandardException) {
                // 5xx 정책 예외의 문구(사유·내부 값이 보간된다)는 내보내지 않는다 — 원인은 서버 로그에 남는다.
                // 클라이언트는 data 의 코드로 분기하므로 코드는 그대로 싣는다. 4xx 는 사용자에게 보여줄 문구라 그대로 둔다.
                if (exception.status >= 500) SERVER_ERROR_MESSAGE else exception.message?: "unknown error"
            } else {
                exception.localizedMessage?: exception.message?: exception::class.simpleName ?: "unknown error"
            }
            val code = if (exception is StandardException) {
                exception.code
            } else {
                null
            }
            return ApiResponse(
                id = id?: "-",
                isSuccess = false,
                message = message,
                data = code,
                timestamp = Instant.now(),
                traceId = traceId?: "-",
            )
        }

        /**
         * 처리되지 않은 예외(500)용 응답 — 예외 메시지·타입은 싣지 않는다(SQL·경로·내부 값이 클라이언트로 새지 않게).
         * 원인은 호출하는 핸들러가 traceId 와 함께 서버 로그에 남긴다.
         * 공용 내부 오류 코드가 따로 없어 data 는 null 이다(정책 예외처럼 코드를 싣지 않는다).
         */
        fun serverError(
            id: String?,
            traceId: String?,
        ): ApiResponse<Any?> {
            return ApiResponse(
                id = id?: "-",
                isSuccess = false,
                message = SERVER_ERROR_MESSAGE,
                data = null,
                timestamp = Instant.now(),
                traceId = traceId?: "-",
            )
        }

        fun clientError(
            id: String?,
            message: String,
            traceId: String?,
        ): ApiResponse<Any?> {
            return ApiResponse(
                id = id?: "-",
                isSuccess = false,
                message = message,
                data = null,
                timestamp = Instant.now(),
                traceId = traceId?: "-",
            )
        }

    }


}