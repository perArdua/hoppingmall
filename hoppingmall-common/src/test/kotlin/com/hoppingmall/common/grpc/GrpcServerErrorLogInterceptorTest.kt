package com.hoppingmall.common.grpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.read.ListAppender
import ch.qos.logback.core.spi.FilterReply
import io.grpc.CallOptions
import io.grpc.ClientInterceptors
import io.grpc.ForwardingServerCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.kotlin.ServerCalls
import io.grpc.stub.ClientCalls
import io.grpc.stub.MetadataUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.EnumSource.Mode
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.same
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.slf4j.LoggerFactory
import org.slf4j.Marker
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@DisplayName("gRPC 서버의 예상 못 한 예외 로그")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcServerErrorLogInterceptorTest {

    private val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private val closed = LinkedBlockingQueue<Pair<Status, Metadata>>()
    private var handler: suspend (String) -> String = { it }
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        val name = InProcessServerBuilder.generateName()
        server = InProcessServerBuilder.forName(name)
            .addService(
                ServerServiceDefinition.builder(SERVICE)
                    .addMethod(ServerCalls.unaryServerMethodDefinition(Dispatchers.Default, METHOD) { handler(it) })
                    .build()
            )
            .intercept(GrpcServerErrorLogInterceptor())
            .intercept(closeRecorder())
            .build()
            .start()
        channel = InProcessChannelBuilder.forName(name).build()
        appender.start()
        rootLogger.addAppender(appender)
    }

    @AfterEach
    fun tearDown() {
        rootLogger.detachAppender(appender)
        channel.shutdownNow()
        server.shutdownNow()
        assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun 처리하지_못한_예외는_메서드와_상태와_스택을_ERROR로_한_번_남긴다() {
        handler = { throw IllegalStateException("연결 실패") }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.UNKNOWN)
        val event = errors().single()
        assertThat(event.formattedMessage)
            .isEqualTo("UnhandledException: method=test.EchoService/Echo, status=UNKNOWN, message=연결 실패")
        assertThat(event.throwableProxy.className).isEqualTo(IllegalStateException::class.java.name)
        assertThat(event.throwableProxy.stackTraceElementProxyArray).isNotEmpty()
    }

    @Test
    fun IO_디스패처로_옮겨_던진_예외도_남긴다() {
        handler = { withContext(Dispatchers.IO) { throw IllegalStateException("연결 실패") } }

        assertThat(failedCall().status.code).isEqualTo(Status.Code.UNKNOWN)
        assertThat(errors().single().throwableProxy.className).isEqualTo(IllegalStateException::class.java.name)
    }

    @Test
    fun Error도_남긴다() {
        handler = { throw StackOverflowError() }

        assertThat(failedCall().status.code).isEqualTo(Status.Code.UNKNOWN)
        assertThat(errors().single().throwableProxy.className).isEqualTo(StackOverflowError::class.java.name)
    }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        names = ["UNKNOWN", "INTERNAL", "DATA_LOSS", "UNAVAILABLE", "DEADLINE_EXCEEDED", "RESOURCE_EXHAUSTED", "UNIMPLEMENTED"]
    )
    fun 서버_고장을_뜻하는_상태는_원인이_없어도_ERROR로_남긴다(code: Status.Code) {
        handler = { throw StatusException(code.toStatus().withDescription("설명")) }

        assertThat(failedCall().status.code).isEqualTo(code)
        val event = errors().single()
        assertThat(event.formattedMessage)
            .isEqualTo("UnhandledException: method=test.EchoService/Echo, status=$code, message=설명")
        assertThat(event.throwableProxy).isNull()
    }

    @ParameterizedTest
    @EnumSource(
        value = Status.Code::class,
        mode = Mode.EXCLUDE,
        names = ["OK", "UNKNOWN", "INTERNAL", "DATA_LOSS", "UNAVAILABLE", "DEADLINE_EXCEEDED", "RESOURCE_EXHAUSTED", "UNIMPLEMENTED"]
    )
    fun 요청에_대한_답과_취소는_원인이_있어도_남기지_않는다(code: Status.Code) {
        handler = { throw StatusException(code.toStatus().withCause(IllegalArgumentException("형식 오류"))) }

        assertThat(failedCall().status.code).isEqualTo(code)
        assertThat(appender.list).isEmpty()
    }

    @Test
    fun 정상_응답은_남기지_않는다() {
        assertThat(call()).isEqualTo(REQUEST_BODY)
        assertThat(appender.list).isEmpty()
    }

    @Test
    fun 부른_쪽의_기한이_지나_취소된_요청은_남기지_않는다() {
        handler = { awaitCancellation() }

        val received = failedCall(CallOptions.DEFAULT.withDeadlineAfter(300, TimeUnit.MILLISECONDS))

        assertThat(received.status.code).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        assertThat(nextClosed().first.code).isEqualTo(Status.Code.CANCELLED)
        assertThat(appender.list).isEmpty()
    }

    @Test
    fun 부른_쪽이_떠난_뒤에_난_고장은_남긴다() {
        val callerLeft = CountDownLatch(1)
        handler = {
            withContext(Dispatchers.IO) {
                callerLeft.await(10, TimeUnit.SECONDS)
                throw IllegalStateException("연결 실패")
            }
        }

        failedCall(CallOptions.DEFAULT.withDeadlineAfter(300, TimeUnit.MILLISECONDS))
        callerLeft.countDown()

        assertThat(nextClosed().first.code).isEqualTo(Status.Code.UNKNOWN)
        assertThat(errors().single().throwableProxy.message).isEqualTo("연결 실패")
    }

    @Test
    fun 상태와_설명과_트레일러를_바꾸지_않는다() {
        val cause = IllegalStateException("원인")
        val trailers = Metadata().apply { put(TRAILER_KEY, "trailer-value") }
        handler = { throw StatusException(Status.INTERNAL.withDescription("설명").withCause(cause), trailers) }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(received.status.description).isEqualTo("설명")
        assertThat(received.trailers!!.get(TRAILER_KEY)).isEqualTo("trailer-value")
        val (status, sentTrailers) = nextClosed()
        assertThat(status.cause).isSameAs(cause)
        assertThat(sentTrailers.keys()).containsExactly(TRAILER_KEY.name())
        val event = errors().single()
        assertThat(event.formattedMessage)
            .isEqualTo("UnhandledException: method=test.EchoService/Echo, status=INTERNAL, message=설명")
        assertThat(event.throwableProxy.message).isEqualTo("원인")
    }

    @Test
    fun 메시지를_읽을_수_없는_예외도_부른_쪽은_바로_UNKNOWN을_받고_예외_이름을_남긴다() {
        handler = { throw UnreadableMessageException() }

        val received = failedCall(CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS))

        assertThat(received.status.code).isEqualTo(Status.Code.UNKNOWN)
        val event = errors().single()
        assertThat(event.formattedMessage).isEqualTo(
            "UnhandledException: method=test.EchoService/Echo, status=UNKNOWN, " +
                "exception=${UnreadableMessageException::class.java.name}"
        )
        assertThat(event.throwableProxy).isNull()
    }

    @Test
    fun 설명이_있어도_원인의_메시지를_읽을_수_없으면_예외_이름을_남기고_한_번만_닫는다() {
        val status = Status.INTERNAL.withDescription("설명").withCause(UnreadableMessageException())

        assertClosedOnceUnchanged(status)

        assertThat(errors().single().formattedMessage).isEqualTo(
            "UnhandledException: method=test.EchoService/Echo, status=INTERNAL, " +
                "exception=${UnreadableMessageException::class.java.name}"
        )
    }

    @Test
    fun 로그를_전혀_남길_수_없어도_예외를_내지_않고_한_번만_닫는다() {
        val brokenLogging = object : TurboFilter() {
            override fun decide(
                marker: Marker?, logger: Logger, level: Level, format: String?, params: Array<out Any?>?, t: Throwable?
            ): FilterReply {
                if (logger.name == GrpcServerErrorLogInterceptor::class.java.name) throw StackOverflowError()
                return FilterReply.NEUTRAL
            }
        }
        rootLogger.loggerContext.addTurboFilter(brokenLogging)
        try {
            assertClosedOnceUnchanged(Status.UNKNOWN.withCause(IllegalStateException("연결 실패")))
        } finally {
            rootLogger.loggerContext.turboFilterList.remove(brokenLogging)
        }
    }

    @Test
    fun 요청_헤더와_본문은_로그에_없다() {
        handler = { throw IllegalStateException("연결 실패") }

        failedCall()

        val event = errors().single()
        val logged = listOf(event.formattedMessage, event.throwableProxy.message)
        assertThat(logged).noneMatch { it.contains(TOKEN) || it.contains(REQUEST_BODY) }
    }

    private fun assertClosedOnceUnchanged(status: Status) {
        val trailers = Metadata()
        val call = mock<ServerCall<String, String>> { on { methodDescriptor } doReturn METHOD }

        GrpcServerErrorLogInterceptor().interceptCall(call, Metadata()) { intercepted, _ ->
            intercepted.close(status, trailers)
            object : ServerCall.Listener<String>() {}
        }

        verify(call, times(1)).close(any(), any())
        verify(call).close(same(status), same(trailers))
    }

    private fun failedCall(options: CallOptions = CallOptions.DEFAULT): StatusRuntimeException =
        catchThrowableOfType(StatusRuntimeException::class.java) { call(options) }

    private fun call(options: CallOptions = CallOptions.DEFAULT): String {
        val headers = Metadata().apply { put(TOKEN_KEY, TOKEN) }
        val tokenHeader = MetadataUtils.newAttachHeadersInterceptor(headers)
        return ClientCalls.blockingUnaryCall(
            ClientInterceptors.intercept(channel, tokenHeader), METHOD, options, REQUEST_BODY
        )
    }

    private fun errors(): List<ILoggingEvent> = appender.list.filter { it.level == Level.ERROR }

    private fun nextClosed(): Pair<Status, Metadata> = checkNotNull(closed.poll(10, TimeUnit.SECONDS))

    private fun closeRecorder() = object : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> = next.startCall(
            object : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                override fun close(status: Status, trailers: Metadata) {
                    closed.add(status to trailers)
                    super.close(status, trailers)
                }
            },
            headers
        )
    }

    private class UnreadableMessageException : RuntimeException() {
        override val message: String
            get() = throw IllegalStateException("메시지를 읽을 수 없음")
    }

    private object TextMarshaller : MethodDescriptor.Marshaller<String> {
        override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())
        override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    private companion object {
        const val SERVICE = "test.EchoService"
        const val TOKEN = "secret-internal-token"
        const val REQUEST_BODY = "request-body-value"
        val TOKEN_KEY: Metadata.Key<String> = Metadata.Key.of("x-internal-token", Metadata.ASCII_STRING_MARSHALLER)
        val TRAILER_KEY: Metadata.Key<String> = Metadata.Key.of("x-trailer", Metadata.ASCII_STRING_MARSHALLER)
        val METHOD: MethodDescriptor<String, String> = MethodDescriptor.newBuilder(TextMarshaller, TextMarshaller)
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Echo"))
            .build()
    }
}
