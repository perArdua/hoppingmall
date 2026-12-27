package com.hoppingmall.common.grpc

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.common.config.InternalRestTemplateConfig
import com.hoppingmall.common.config.TraceCommentStatementInspector
import com.hoppingmall.common.grpc.RequestContextTestServer.Companion.BLOCKING
import com.hoppingmall.common.grpc.RequestContextTestServer.Companion.COROUTINE
import com.hoppingmall.common.grpc.RequestContextTestServer.Companion.SERVICE_NAME
import com.hoppingmall.common.grpc.RequestContextTestServer.Companion.currentMdc
import com.hoppingmall.common.grpc.RequestContextTestServer.Companion.requestMdc
import io.grpc.CallOptions
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.ClientCalls
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.http.HttpMethod
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestTemplate
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@DisplayName("gRPC로 넘긴 traceId와 userId")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcRequestContextPropagationTest {

    private val server = RequestContextTestServer()
    private val ownDispatcher: ExecutorCoroutineDispatcher = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
    private val seen = ConcurrentLinkedQueue<Map<String, String>>()

    @AfterEach
    fun tearDown() {
        server.close()
        ownDispatcher.close()
        MDC.clear()
    }

    @Test
    fun 코루틴_처리_코드는_디스패처를_옮기고_멈췄다_이어져도_부른_쪽의_값을_본다() {
        server.coroutineHandler = {
            seen.add(requestMdc())
            withContext(Dispatchers.IO) { seen.add(requestMdc()) }
            seen.add(requestMdc())
            delay(20)
            seen.add(requestMdc())
            withContext(ownDispatcher) {
                seen.add(requestMdc())
                delay(20)
                seen.add(requestMdc())
            }
            seen.add(requestMdc())
            it
        }

        server.callWithMdc(CALLER)

        assertThat(seen.toList()).isEqualTo(List(7) { CALLER + ("service" to SERVICE_NAME) })
    }

    @Test
    fun 코루틴이_아닌_처리_코드도_부른_쪽의_값을_본다() {
        server.blockingHandler = { seen.add(requestMdc()); it }

        server.callWithMdc(CALLER, BLOCKING)

        assertThat(seen).containsExactly(CALLER + ("service" to SERVICE_NAME))
    }

    @Test
    fun 부르는_쪽은_MDC의_값을_HTTP_머리말과_같은_이름으로_싣는다() {
        server.callWithMdc(CALLER + ("other" to "x"))

        val headers = server.receivedHeaders.single()
        assertThat(headers.keys().filter { it.startsWith("x-") })
            .containsExactlyInAnyOrder("x-trace-id", "x-global-trace-id", "x-user-id")
        assertThat(headers.text("x-trace-id")).isEqualTo(CALLER_TRACE_ID)
        assertThat(headers.text("x-global-trace-id")).isEqualTo("global-trace-1")
        assertThat(headers.text("x-user-id")).isEqualTo("42")
    }

    @Test
    fun 받는_쪽이_버릴_globalTraceId는_싣지_않는다() {
        val longest = "a".repeat(64)

        listOf(longest, longest + "a", "a_b").forEach { server.callWithMdc(CALLER + ("globalTraceId" to it)) }

        assertThat(server.receivedHeaders.map { it.text("x-global-trace-id") }).isEqualTo(listOf(longest, null, null))
    }

    @Test
    fun MDC가_비어_있으면_아무것도_싣지_않고_받는_쪽이_traceId를_새로_만든다() {
        server.coroutineHandler = { seen.add(requestMdc()); it }

        repeat(2) { server.callWithMdc(emptyMap()) }

        assertThat(server.receivedHeaders.toList()).hasSize(2).allSatisfy { headers ->
            assertThat(headers.keys()).noneMatch { it.startsWith("x-") }
        }
        assertThat(seen.toList()).hasSize(2).allSatisfy {
            assertThat(it.keys).containsExactlyInAnyOrder("traceId", "service")
            assertThat(it["traceId"]).matches(GENERATED_TRACE_ID)
        }
        assertThat(seen.map { it["traceId"] }).doesNotHaveDuplicates()
    }

    @Test
    fun 옛_클라이언트처럼_userId만_보내면_traceId만_새로_만든다() {
        val mdc = mdcSeenWith(GrpcRequestContextKeys.USER_ID to "42")

        assertThat(mdc).containsEntry("userId", "42").doesNotContainKey("globalTraceId")
        assertThat(mdc["traceId"]).matches(GENERATED_TRACE_ID)
    }

    @Test
    fun 추적_스팬이_있으면_머리말_대신_스팬의_값을_쓴다() {
        RequestContextTestServer(currentSpan(TRACE_ID, SPAN_ID)).use { traced ->
            traced.coroutineHandler = { withContext(Dispatchers.IO) { requestMdc(); seen.add(currentMdc()) }; it }

            traced.callWithMdc(CALLER)

            assertThat(seen).containsExactly(
                CALLER + mapOf("service" to SERVICE_NAME, "traceId" to TRACE_ID, "spanId" to SPAN_ID)
            )
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "1 */ DROP TABLE orders /*", "*/", "", "caller-trace-1",
            "4bf92f3577b34da6a3ce929d0e0e473", "4bf92f3577b34da6a3ce929d0e0e47360",
            "4BF92F3577B34DA6A3CE929D0E0E4736", "00000000000000000000000000000000"
        ]
    )
    fun 추적의_형식이_아닌_traceId는_버리고_새로_만든다(value: String) {
        val mdc = mdcSeenWith(GrpcRequestContextKeys.TRACE_ID to value)

        assertThat(mdc["traceId"]).matches(GENERATED_TRACE_ID).isNotEqualTo(value)
    }

    @ParameterizedTest
    @ValueSource(strings = ["1 */ DROP TABLE orders /*", "*/", "a b", "a_b", "a;b", ""])
    fun 형식이_다른_globalTraceId는_MDC에_넣지_않는다(value: String) {
        val mdc = mdcSeenWith(GrpcRequestContextKeys.GLOBAL_TRACE_ID to value)

        assertThat(mdc).doesNotContainKey("globalTraceId")
    }

    @ParameterizedTest
    @ValueSource(strings = ["7 */ DROP TABLE orders /*", "*/", "-1", "1e5", "7a", "", "12345678901234567890"])
    fun 숫자가_아닌_userId는_MDC에_넣지_않는다(value: String) {
        val mdc = mdcSeenWith(GrpcRequestContextKeys.USER_ID to value)

        assertThat(mdc).doesNotContainKey("userId")
    }

    @Test
    fun globalTraceId는_64자까지_userId는_19자리까지_받는다() {
        val longest = "a".repeat(64)

        val accepted = mdcSeenWith(
            GrpcRequestContextKeys.GLOBAL_TRACE_ID to longest, GrpcRequestContextKeys.USER_ID to "${Long.MAX_VALUE}"
        )
        val refused = mdcSeenWith(GrpcRequestContextKeys.GLOBAL_TRACE_ID to longest + "a")

        assertThat(accepted).containsEntry("globalTraceId", longest).containsEntry("userId", "${Long.MAX_VALUE}")
        assertThat(refused).doesNotContainKey("globalTraceId")
    }

    @Test
    fun 주석을_닫는_값을_보내도_SQL_주석은_하나뿐이다() {
        val closing = "1 */ DROP TABLE orders /*"
        server.coroutineHandler = { TraceCommentStatementInspector().inspect("select 1") }

        val sql = server.callWithHeaders(
            GrpcRequestContextKeys.TRACE_ID to closing, GrpcRequestContextKeys.USER_ID to closing
        )

        assertThat(sql).matches("""/\* traceId=[0-9a-f]{32} \*/ select 1""")
    }

    @Test
    fun 처리하지_못한_예외의_로그에도_부른_쪽의_값이_있다() {
        RequestContextTestServer(GrpcServerErrorLogInterceptor()).use { logging ->
            logging.coroutineHandler = { withContext(Dispatchers.IO) { throw IllegalStateException("연결 실패") } }
            logging.blockingHandler = { throw IllegalStateException("연결 실패") }

            val events = eventsWhile {
                listOf(COROUTINE, BLOCKING).forEach { rpc -> assertThat(statusOf(logging, rpc)).isEqualTo(Status.Code.UNKNOWN) }
            }

            assertThat(events).hasSize(2).allSatisfy {
                assertThat(it.mdcPropertyMap - "spanId").isEqualTo(CALLER + ("service" to SERVICE_NAME))
            }
        }
    }

    @Test
    fun 처리_코드가_다시_부르는_gRPC에_같은_값이_실린다() {
        server.coroutineHandler = { withContext(Dispatchers.IO) { server.call(server.channel, BLOCKING) } }
        server.blockingHandler = { seen.add(requestMdc()); it }

        server.callWithMdc(CALLER)

        assertThat(seen).containsExactly(CALLER + ("service" to SERVICE_NAME))
    }

    @Test
    fun 처리_코드가_다시_부르는_HTTP에_같은_값이_실린다() {
        val restTemplate = RestTemplate()
        InternalRestTemplateConfig("token").internalTokenRestTemplateCustomizer().customize(restTemplate)
        val http = MockRestServiceServer.bindTo(restTemplate).build()
        http.expect(requestTo("http://other/api")).andExpect(method(HttpMethod.GET))
            .andExpect(header("X-Trace-Id", CALLER_TRACE_ID))
            .andExpect(header("X-Global-Trace-Id", "global-trace-1"))
            .andExpect(header("X-User-Id", "42"))
            .andRespond(withSuccess())
        server.coroutineHandler = {
            delay(20)
            withContext(Dispatchers.IO) { restTemplate.getForEntity("http://other/api", String::class.java) }
            it
        }

        server.callWithMdc(CALLER)

        http.verify()
    }

    @Test
    fun 동시에_들어온_요청의_값은_섞이지_않는다() {
        val mixed = ConcurrentLinkedQueue<String>()
        val threadsOfRequest = ConcurrentLinkedQueue<Int>()
        server.coroutineHandler = {
            val expected = currentMdc()
            val threads = mutableSetOf(Thread.currentThread())
            repeat(5) {
                listOf(Dispatchers.Default, ownDispatcher, Dispatchers.IO).forEach { dispatcher ->
                    withContext(dispatcher) {
                        delay(1)
                        threads.add(Thread.currentThread())
                        if (currentMdc() != expected) mixed.add("$expected -> ${currentMdc()}")
                    }
                }
            }
            threadsOfRequest.add(threads.size)
            "${expected["userId"]} ${expected["traceId"]}"
        }
        val callers = Executors.newFixedThreadPool(16)

        val answers = try {
            callers.invokeAll(
                (1..200).map { user ->
                    Callable { user to server.callWithMdc(mapOf("userId" to "$user", "traceId" to traceIdOf(user))) }
                }
            ).map { it.get(20, TimeUnit.SECONDS) }
        } finally {
            callers.shutdownNow()
        }

        assertThat(answers).hasSize(200).allSatisfy { (user, answer) -> assertThat(answer).isEqualTo("$user ${traceIdOf(user)}") }
        assertThat(mixed).isEmpty()
        assertThat(threadsOfRequest).anyMatch { it > 1 }
    }

    @Test
    fun 끝난_요청과_실패한_요청과_취소된_요청의_값이_어느_스레드에도_남지_않는다() {
        server.coroutineHandler = {
            val user = currentMdc().getValue("userId").toInt()
            withContext(Dispatchers.IO) { delay(1) }
            withContext(ownDispatcher) { delay(1) }
            when (user % 3) {
                0 -> it
                1 -> throw IllegalStateException("연결 실패")
                else -> awaitCancellation()
            }
        }
        val callers = Executors.newFixedThreadPool(8)
        try {
            callers.invokeAll((1..60).map { user -> Callable { runCatching { shortCall(user) } } })
        } finally {
            callers.shutdownNow()
        }
        repeat(20) { user -> server.callWithMdc(mapOf("userId" to "$user", "traceId" to traceIdOf(user)), BLOCKING) }
        server.finishCalls()

        assertThat(mdcLeftOnCallbackThreads()).hasSize(RequestContextTestServer.CALLBACK_THREADS).containsOnly(emptyMap())
        assertThat(mdcLeftOn(ownDispatcher to 2)).hasSize(2).containsOnly(emptyMap())
        val processors = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val ioThreads = processors.coerceAtLeast(64)
        assertThat(mdcLeftOn(Dispatchers.Default to processors, Dispatchers.IO to ioThreads))
            .hasSize(processors + ioThreads)
            .containsOnly(emptyMap())
    }

    private fun shortCall(user: Int): String {
        MDC.setContextMap(mapOf("userId" to "$user", "traceId" to traceIdOf(user)))
        try {
            return ClientCalls.blockingUnaryCall(
                server.channel, COROUTINE, CallOptions.DEFAULT.withDeadlineAfter(1, TimeUnit.SECONDS), "request"
            )
        } finally {
            MDC.clear()
        }
    }

    private fun mdcLeftOnCallbackThreads(): List<Map<String, String>> {
        val everyThreadBusy = CyclicBarrier(RequestContextTestServer.CALLBACK_THREADS)
        return server.callbackThreads.invokeAll(
            List(RequestContextTestServer.CALLBACK_THREADS) {
                Callable { everyThreadBusy.await(10, TimeUnit.SECONDS); currentMdc() }
            }
        ).map { it.get() }
    }

    private fun mdcLeftOn(vararg pools: Pair<CoroutineDispatcher, Int>): List<Map<String, String>> {
        val everyThreadBusy = CyclicBarrier(pools.sumOf { it.second })
        return runBlocking {
            pools.flatMap { (dispatcher, size) ->
                List(size) {
                    CoroutineScope(dispatcher).async { everyThreadBusy.await(20, TimeUnit.SECONDS); currentMdc() }
                }
            }.awaitAll()
        }
    }

    private fun mdcSeenWith(vararg headers: Pair<Metadata.Key<String>, String>): Map<String, String> {
        seen.clear()
        server.coroutineHandler = { seen.add(requestMdc()); it }
        server.callWithHeaders(*headers)
        return seen.single()
    }

    private fun statusOf(callee: RequestContextTestServer, rpc: MethodDescriptor<String, String>): Status.Code =
        catchThrowableOfType(StatusRuntimeException::class.java) { callee.callWithMdc(CALLER, rpc) }.status.code

    private fun eventsWhile(calls: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(GrpcServerErrorLogInterceptor::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            calls()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list
    }

    private fun currentSpan(traceId: String, spanId: String) = object : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> {
            val span = SpanContext.create(traceId, spanId, TraceFlags.getSampled(), TraceState.getDefault())
            return Span.wrap(span).makeCurrent().use { next.startCall(call, headers) }
        }
    }

    private fun Metadata.text(name: String): String? = get(Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER))

    private fun traceIdOf(user: Int): String = "%032x".format(user)

    private companion object {
        const val CALLER_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        val CALLER = mapOf("traceId" to CALLER_TRACE_ID, "globalTraceId" to "global-trace-1", "userId" to "42")
        const val GENERATED_TRACE_ID = "(?!0{32})[0-9a-f]{32}"
        const val TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        const val SPAN_ID = "b7ad6b7169203331"
    }
}
