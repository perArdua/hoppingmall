package com.hoppingmall.common.grpc

import com.hoppingmall.common.grpc.RequestContextTestServer.Companion.currentMdc
import com.hoppingmall.common.grpc.RequestContextTestServer.Companion.requestMdc
import io.grpc.Metadata
import io.grpc.ServerCall
import io.opentelemetry.api.trace.Span
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.mock
import org.slf4j.MDC

@DisplayName("gRPC 서버 인터셉터가 스레드에 넣고 되돌리는 값")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcRequestContextServerInterceptorTest {

    private val interceptor = GrpcRequestContextServerInterceptor("callee-service")
    private val seen = mutableListOf<Map<String, String>>()
    private var failure: RuntimeException? = null

    @BeforeEach
    fun setUp() {
        MDC.setContextMap(LEFT_BY_OTHERS)
    }

    @AfterEach
    fun tearDown() {
        MDC.clear()
    }

    @Test
    fun 호출을_시작할_때_요청의_값만_보이고_끝나면_스레드가_원래대로_돌아간다() {
        startCall()

        assertThat(seen).containsExactly(REQUEST)
        assertThat(currentMdc()).isEqualTo(LEFT_BY_OTHERS)
        assertThat(Span.current().spanContext.isValid).isFalse()
    }

    @Test
    fun 호출을_시작하다_실패해도_스레드가_원래대로_돌아간다() {
        failure = IllegalStateException("시작 실패")

        assertThrows<IllegalStateException> { startCall() }

        assertThat(currentMdc()).isEqualTo(LEFT_BY_OTHERS)
        assertThat(Span.current().spanContext.isValid).isFalse()
    }

    @ParameterizedTest
    @EnumSource(Callback::class)
    fun 콜백마다_요청의_값만_보이고_끝나면_스레드가_원래대로_돌아간다(callback: Callback) {
        val listener = startCall()
        seen.clear()

        callback.fire(listener)

        assertThat(seen).containsExactly(REQUEST)
        assertThat(currentMdc()).isEqualTo(LEFT_BY_OTHERS)
        assertThat(Span.current().spanContext.isValid).isFalse()
    }

    @ParameterizedTest
    @EnumSource(Callback::class)
    fun 콜백이_실패해도_스레드가_원래대로_돌아간다(callback: Callback) {
        val listener = startCall()
        failure = IllegalStateException("콜백 실패")

        assertThrows<IllegalStateException> { callback.fire(listener) }

        assertThat(currentMdc()).isEqualTo(LEFT_BY_OTHERS)
        assertThat(Span.current().spanContext.isValid).isFalse()
    }

    @Test
    fun 비어_있던_스레드는_다시_비운다() {
        MDC.clear()

        startCall().onHalfClose()

        assertThat(currentMdc()).isEmpty()
    }

    private fun startCall(): ServerCall.Listener<String> {
        val headers = Metadata().apply { put(GrpcRequestContextKeys.TRACE_ID, TRACE_ID) }
        return interceptor.interceptCall(mock<ServerCall<String, String>>(), headers) { _, _ ->
            record()
            RecordingListener()
        }
    }

    private fun record() {
        seen.add(requestMdc())
        failure?.let { throw it }
    }

    enum class Callback(val fire: (ServerCall.Listener<String>) -> Unit) {
        MESSAGE({ it.onMessage("request") }),
        HALF_CLOSE({ it.onHalfClose() }),
        CANCEL({ it.onCancel() }),
        COMPLETE({ it.onComplete() }),
        READY({ it.onReady() })
    }

    private inner class RecordingListener : ServerCall.Listener<String>() {
        override fun onMessage(message: String) = record()
        override fun onHalfClose() = record()
        override fun onCancel() = record()
        override fun onComplete() = record()
        override fun onReady() = record()
    }

    private companion object {
        const val TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        val LEFT_BY_OTHERS = mapOf("userId" to "999", "traceId" to "other-trace", "jobName" to "other")
        val REQUEST = mapOf("traceId" to TRACE_ID, "service" to "callee-service")
    }
}
