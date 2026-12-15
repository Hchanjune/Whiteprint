package org.whiteprint.platform.adapter.web.servlet.configurations

import io.github.hchanjune.omk.core.context.ManagedContext
import io.github.hchanjune.omk.servlet.Operations
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.whiteprint.platform.core.kernel.model.ApiResponse
import org.whiteprint.platform.core.kernel.policy.Policy
import org.whiteprint.platform.core.kernel.policy.exception.StandardException

/**
 * 5xx 응답(처리되지 않은 예외·5xx 정책 예외)에 내부 문구가 실리지 않고, 원인은 서버 로그에 한 번만 남는지 확인한다.
 * OMK 가 이미 잡은 예외(ExceptionCapturingResolver)는 OMK failure 로그가 남기므로 핸들러는 다시 찍지 않는다.
 */
@ExtendWith(OutputCaptureExtension::class)
class PlatformExceptionHandlerTest {

    private enum class TestPolicy(override val status: Int, override val code: String, override val message: String) : Policy {
        EXTERNAL(502, "TEST_EXTERNAL_ERROR", "External provider error: [[reason]]"),
        NOT_FOUND(404, "TEST_NOT_FOUND", "Item [[id]] not found"),
    }

    private class TestException(policy: TestPolicy, attributes: Map<String, Any>) : StandardException(policy, attributes)

    private val handler = PlatformExceptionHandler()

    @AfterEach
    fun clear() = Operations.clear()

    @Test
    @DisplayName("500 fallback: 고정 문구·data null — 예외 문구는 응답에 없고 로그에는 남는다")
    fun unknownExceptionDoesNotLeak(output: CapturedOutput) {
        val secret = "jdbc:postgresql://10.0.0.5/episode password=hunter2"
        val response = handler.handleUnknownException(IllegalStateException(secret))
        val body = response.body!!

        assertEquals(500, response.statusCode.value())
        assertFalse(body.isSuccess)
        assertEquals(ApiResponse.SERVER_ERROR_MESSAGE, body.message)
        assertNull(body.data)
        assertFalse(body.toString().contains("hunter2"))
        assertFalse(body.toString().contains("IllegalStateException"))

        assertTrue(output.toString().contains("Server error response"))
        assertTrue(output.toString().contains(secret), "원인은 서버 로그에 남아야 한다")
    }

    @Test
    @DisplayName("5xx 정책 예외: 문구는 고정, data 는 코드 그대로 — 사유는 로그에만")
    fun serverPolicyExceptionHidesReason(output: CapturedOutput) {
        val response = handler.handleStandardException(TestException(TestPolicy.EXTERNAL, mapOf("reason" to "vault 10.0.0.7 timeout")))
        val body = response.body!!

        assertEquals(502, response.statusCode.value())
        assertEquals(ApiResponse.SERVER_ERROR_MESSAGE, body.message)
        assertEquals("TEST_EXTERNAL_ERROR", body.data)
        assertFalse(body.toString().contains("10.0.0.7"))
        assertTrue(output.toString().contains("vault 10.0.0.7 timeout"))
    }

    @Test
    @DisplayName("4xx 정책 예외: 문구·코드 모두 예전 그대로, 로그도 남기지 않는다")
    fun clientPolicyExceptionUnchanged(output: CapturedOutput) {
        val response = handler.handleStandardException(TestException(TestPolicy.NOT_FOUND, mapOf("id" to "42")))
        val body = response.body!!

        assertEquals(404, response.statusCode.value())
        assertEquals("Item 42 not found", body.message)
        assertEquals("TEST_NOT_FOUND", body.data)
        assertFalse(output.toString().contains("Server error response"))
    }

    @Test
    @DisplayName("OMK 가 이미 잡은 예외는 핸들러가 다시 로그하지 않는다(중복 방지) — traceId 는 응답에 실린다")
    fun capturedByOmkIsNotLoggedAgain(output: CapturedOutput) {
        val exception = IllegalStateException("captured-by-omk")
        val context = ManagedContext(spanIdProvider = { "span" }).apply {
            injectTraceId("trace-1")
            recordException(exception)
        }
        Operations.applyContext(context)

        val body = handler.handleUnknownException(exception).body!!

        assertEquals("trace-1", body.traceId)
        assertFalse(output.toString().contains("Server error response"))
    }

    @Test
    @DisplayName("OMK 컨텍스트가 있어도 잡히지 않은 예외는 traceId 와 함께 로그한다")
    fun notCapturedIsLoggedWithTraceId(output: CapturedOutput) {
        Operations.applyContext(ManagedContext(spanIdProvider = { "span" }).apply { injectTraceId("trace-2") })

        handler.handleUnknownException(IllegalStateException("not-captured"))

        assertTrue(output.toString().contains("Server error response [traceId=trace-2]"))
        assertTrue(output.toString().contains("not-captured"))
    }
}
