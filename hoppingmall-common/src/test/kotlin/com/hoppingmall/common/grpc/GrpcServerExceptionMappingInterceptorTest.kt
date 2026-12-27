package com.hoppingmall.common.grpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.hoppingmall.common.ApiResponse
import com.hoppingmall.common.BusinessException
import com.hoppingmall.common.CommonErrorCode
import com.hoppingmall.common.ErrorCode
import com.hoppingmall.common.GlobalExceptionHandler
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
import io.grpc.ServerInterceptors
import io.grpc.ServerServiceDefinition
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.kotlin.ServerCalls
import io.grpc.kotlin.ClientCalls as CoroutineClientCalls
import io.grpc.stub.ClientCalls
import io.grpc.stub.MetadataUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowableOfType
import org.hibernate.exception.ConstraintViolationException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.sql.SQLException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

@DisplayName("gRPC 서버의 예외 대응")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcServerExceptionMappingInterceptorTest {

    private val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private val closed = LinkedBlockingQueue<ClosedCall>()
    private var handler: suspend (String) -> String = { it }
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        val name = InProcessServerBuilder.generateName()
        val service = ServerServiceDefinition.builder(SERVICE)
            .addMethod(ServerCalls.unaryServerMethodDefinition(Dispatchers.Default, METHOD) { handler(it) })
            .build()
        server = InProcessServerBuilder.forName(name)
            .addService(
                ServerInterceptors.interceptForward(
                    service, closeRecorder(), GrpcServerErrorLogInterceptor(), GrpcServerExceptionMappingInterceptor()
                )
            )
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

    @ParameterizedTest
    @CsvSource(
        "BAD_REQUEST, INVALID_ARGUMENT, true",
        "UNAUTHORIZED, UNAUTHENTICATED, true",
        "FORBIDDEN, PERMISSION_DENIED, true",
        "NOT_FOUND, NOT_FOUND, true",
        "CONFLICT, FAILED_PRECONDITION, true",
        "UNPROCESSABLE_ENTITY, FAILED_PRECONDITION, true",
        "TOO_MANY_REQUESTS, ABORTED, true",
        "INTERNAL_SERVER_ERROR, INTERNAL, false",
        "SERVICE_UNAVAILABLE, INTERNAL, false"
    )
    fun 업무_예외는_오류_코드와_함께_정해진_상태로_나가고_서킷은_거절을_세지_않는다(
        httpStatus: HttpStatus, expected: Status.Code, notCountedByCircuitBreaker: Boolean
    ) {
        handler = { throw BusinessException(TestErrorCode(httpStatus)) }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(expected)
        assertThat(received.status.description).isEqualTo("업무 메시지")
        assertThat(errorCodeOf(received)).isEqualTo("TST001")
        assertThat(GrpcRequestAnswerPredicate().test(received)).isEqualTo(notCountedByCircuitBreaker)
        val event = appender.list.single()
        assertThat(event.level).isEqualTo(Level.WARN)
        assertThat(event.formattedMessage)
            .isEqualTo("BusinessException: method=test.EchoService/Echo, code=TST001, message=업무 메시지")
        assertThat(event.throwableProxy).isNull()
    }

    @ParameterizedTest
    @EnumSource(HttpStatus::class)
    fun 어떤_HTTP_상태의_업무_예외도_UNKNOWN으로_나가지_않는다(httpStatus: HttpStatus) {
        handler = { throw BusinessException(TestErrorCode(httpStatus)) }

        assertThat(failedCall().status.code).isNotIn(Status.Code.UNKNOWN, Status.Code.OK)
    }

    @Test
    fun IO_디스패처에서_던진_업무_예외도_같다() {
        handler = { withContext(Dispatchers.IO) { throw BusinessException(TestErrorCode(HttpStatus.NOT_FOUND)) } }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.NOT_FOUND)
        assertThat(errorCodeOf(received)).isEqualTo("TST001")
    }

    @ParameterizedTest
    @MethodSource("failures")
    fun 같은_예외에_HTTP와_같은_오류_코드를_주고_같은_레벨로_남긴다(failure: Exception) {
        val overHttp = codeOverHttp(failure)
        val httpEvent = appender.list.single()
        appender.list.clear()
        handler = { throw failure }

        val received = failedCall()

        assertThat(errorCodeOf(received)).isEqualTo(overHttp)
        val grpcEvent = appender.list.single()
        assertThat(grpcEvent.level).isEqualTo(httpEvent.level)
        assertThat(grpcEvent.throwableProxy == null).isEqualTo(httpEvent.throwableProxy == null)
        assertThat(grpcEvent.formattedMessage.substringBefore(":")).isEqualTo(httpEvent.formattedMessage.substringBefore(":"))
    }

    @Test
    fun 잘못된_인자는_INVALID_ARGUMENT이고_예외_메시지는_로그에만_남는다() {
        handler = { throw IllegalArgumentException("수량=-1") }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(received.status.description).isEqualTo(CommonErrorCode.INVALID_INPUT.message)
        assertThat(appender.list.single().formattedMessage)
            .isEqualTo("IllegalArgument: method=test.EchoService/Echo, message=수량=-1")
    }

    @Test
    fun 잘못된_상태는_서킷이_세는_INTERNAL이고_예외_메시지와_스택은_로그에만_남는다() {
        handler = { throw IllegalStateException("상태=CLOSED") }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(received.status.description).isEqualTo(CommonErrorCode.INVALID_STATE.message)
        assertThat(errorCodeOf(received)).isEqualTo("C002")
        val event = appender.list.single()
        assertThat(event.formattedMessage).isEqualTo("IllegalState: method=test.EchoService/Echo, message=상태=CLOSED")
        assertThat(event.throwableProxy.className).isEqualTo(IllegalStateException::class.java.name)
    }

    @Test
    fun 유니크_위반은_제약_이름만_로그에_남고_DB_메시지는_어디에도_없다() {
        handler = { throw uniqueViolation() }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(received.status.description).isEqualTo(CommonErrorCode.DUPLICATE_RESOURCE.message)
        assertThat(errorCodeOf(received)).isEqualTo("C003")
        val event = appender.list.single()
        assertThat(event.level).isEqualTo(Level.WARN)
        assertThat(event.formattedMessage).isEqualTo("DuplicateResource: method=test.EchoService/Echo, constraint=users.uk_email")
        assertThat(event.throwableProxy).isNull()
        assertThat(generateSequence(nextClosed().status.cause) { it.cause }.map { it.toString() }.toList())
            .isNotEmpty().noneMatch { it.contains(DUPLICATED_VALUE) }
    }

    @ParameterizedTest
    @MethodSource("unexpectedFailures")
    fun 예상_못_한_예외는_설명_없는_INTERNAL이고_원인을_ERROR로_한_번_남긴다(failure: Throwable) {
        handler = { throw failure }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(received.status.description).isNull()
        assertThat(errorCodeOf(received)).isEqualTo("S001")
        val event = appender.list.single()
        assertThat(event.level).isEqualTo(Level.ERROR)
        assertThat(event.formattedMessage)
            .isEqualTo("UnhandledException: method=test.EchoService/Echo, status=INTERNAL, message=${failure.message}")
        assertThat(event.throwableProxy.className).isEqualTo(failure.javaClass.name)
    }

    @ParameterizedTest
    @MethodSource("answersFromAnotherService")
    fun 다시_부른_서비스의_상태를_품은_예외는_그_상태와_트레일러를_자기_답으로_내보내지_않는다(answer: Exception) {
        handler = { throw RuntimeException("조회 실패", IllegalStateException("호출 실패", answer)) }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(errorCodeOf(received)).isEqualTo("S001")
        assertThat(received.trailers!!.containsKey(TRAILER_KEY)).isFalse()
        assertThat(appender.list.single().level).isEqualTo(Level.ERROR)
    }

    @Test
    fun 다시_부른_서비스의_상태를_품은_업무_예외는_업무_예외의_답으로_나간다() {
        handler = {
            throw BusinessException(TestErrorCode(HttpStatus.CONFLICT)).apply { initCause(answerFromAnotherService()) }
        }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.FAILED_PRECONDITION)
        assertThat(errorCodeOf(received)).isEqualTo("TST001")
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code::class, mode = EnumSource.Mode.EXCLUDE, names = ["OK"])
    fun 처리_코드가_직접_정한_상태는_설명과_원인과_트레일러까지_그대로_나간다(code: Status.Code) {
        val causes = listOf(null, IllegalArgumentException("형식 오류"), BusinessException(CommonErrorCode.FORBIDDEN), answerFromAnotherService())
        causes.forEach { cause ->
            val trailers = Metadata().apply { put(TRAILER_KEY, "값") }
            val status = code.toStatus().withDescription("직접 쓴 설명").withCause(cause)
            handler = { throw StatusException(status, trailers) }

            val received = failedCall()

            assertThat(received.status.code).isEqualTo(code)
            assertThat(received.status.description).isEqualTo("직접 쓴 설명")
            assertThat(errorCodeOf(received)).isNull()
            val (sentStatus, sentTrailers) = nextClosed()
            assertThat(sentStatus).isSameAs(status)
            assertThat(sentTrailers).isSameAs(trailers)
        }
    }

    @Test
    fun 원인도_설명도_없는_UNKNOWN과_다른_상태_예외를_원인으로_둔_UNKNOWN은_그대로_나간다() {
        val otherAnswers = listOf(null, answerFromAnotherService(), StatusException(Status.NOT_FOUND))
        otherAnswers.map { Status.UNKNOWN.withCause(it) }.forEach { status ->
            handler = { throw StatusRuntimeException(status) }

            val received = failedCall()

            assertThat(received.status.code).isEqualTo(Status.Code.UNKNOWN)
            assertThat(errorCodeOf(received)).isNull()
        }
    }

    @Test
    fun 직접_정한_상태는_원인_안의_다른_서비스_상태와_다르거나_트레일러가_다르면_그대로_나간다() {
        val withoutTrailers = RuntimeException("조회 실패", Status.NOT_FOUND.withDescription("상대의 설명").asException())
        val withTrailers = RuntimeException("조회 실패", answerFromAnotherService())
        val chosen = listOf(
            Status.NOT_FOUND.withDescription("직접 쓴 설명").withCause(withoutTrailers),
            Status.NOT_FOUND.withCause(withoutTrailers),
            Status.INVALID_ARGUMENT.withDescription("상대의 설명").withCause(withoutTrailers),
            Status.UNKNOWN.withCause(withoutTrailers),
            Status.NOT_FOUND.withCause(Status.NOT_FOUND.asException()),
            Status.NOT_FOUND.withCause(Status.NOT_FOUND.asRuntimeException()),
            Status.NOT_FOUND.withDescription("상대의 설명").withCause(withTrailers)
        )
        chosen.forEach { status ->
            handler = { throw StatusException(status) }

            val received = failedCall()

            assertThat(received.status.code).isEqualTo(status.code)
            assertThat(received.status.description).isEqualTo(status.description)
            assertThat(errorCodeOf(received)).isNull()
        }
    }

    @Test
    fun 유니크가_아닌_제약_위반은_HTTP는_500이고_gRPC는_INTERNAL이며_둘_다_S001과_ERROR다() {
        val failure = foreignKeyViolation()
        val overHttp = responseOverHttp(failure)
        assertThat(overHttp.statusCode).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR)
        assertThat((overHttp.body as ApiResponse<*>).code).isEqualTo("S001")
        assertThat(appender.list.single().level).isEqualTo(Level.ERROR)
        appender.list.clear()
        handler = { throw failure }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(received.status.description).isNull()
        assertThat(errorCodeOf(received)).isEqualTo("S001")
        assertThat(appender.list.single().level).isEqualTo(Level.ERROR)
    }

    @Test
    fun 원인이_없는_중복_키_예외도_HTTP는_409이고_gRPC는_INTERNAL이며_둘_다_C003과_WARN이다() {
        val failure = DuplicateKeyException("Duplicate entry '$DUPLICATED_VALUE'")
        val overHttp = responseOverHttp(failure)
        assertThat(overHttp.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((overHttp.body as ApiResponse<*>).code).isEqualTo("C003")
        assertThat(appender.list.single().level).isEqualTo(Level.WARN)
        appender.list.clear()
        handler = { throw failure }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(errorCodeOf(received)).isEqualTo("C003")
        val event = appender.list.single()
        assertThat(event.level).isEqualTo(Level.WARN)
        assertThat(event.formattedMessage).isEqualTo("DuplicateResource: method=test.EchoService/Echo, constraint=unknown")
    }

    @ParameterizedTest
    @MethodSource("cancellations")
    fun 부른_쪽이_기다리는데_난_취소_예외는_HTTP처럼_C002와_WARN과_스택을_남긴다(cancelled: suspend (String) -> String) {
        handler = cancelled

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(received.status.description).isEqualTo(CommonErrorCode.INVALID_STATE.message)
        assertThat(errorCodeOf(received)).isEqualTo("C002")
        assertThat(nextClosed().callCancelled).isFalse()
        val event = appender.list.single()
        assertThat(event.level).isEqualTo(Level.WARN)
        assertThat(event.formattedMessage).startsWith("IllegalState: method=test.EchoService/Echo, message=")
        assertThat(event.throwableProxy).isNotNull()
    }

    @ParameterizedTest
    @MethodSource("departures")
    fun 부른_쪽이_떠났거나_연결이_끊겼거나_서버가_내려가면_CANCELLED_그대로이고_기록하지_않는다(leave: (Departure) -> Unit) {
        val arrived = CountDownLatch(1)
        handler = {
            arrived.countDown()
            awaitCancellation()
        }
        val caller = ClientCalls.futureUnaryCall(channel.newCall(METHOD, CallOptions.DEFAULT), REQUEST)
        assertThat(arrived.await(10, TimeUnit.SECONDS)).isTrue()

        leave(Departure(caller, channel, server))

        assertPassedThrough(nextClosed())
    }

    @Test
    fun 부른_쪽의_기한이_지나면_DEADLINE_EXCEEDED를_받고_서버는_기록하지_않는다() {
        handler = { awaitCancellation() }

        val received = catchThrowableOfType(StatusRuntimeException::class.java) {
            ClientCalls.blockingUnaryCall(
                channel, METHOD, CallOptions.DEFAULT.withDeadlineAfter(300, TimeUnit.MILLISECONDS), REQUEST
            )
        }

        assertThat(received.status.code).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        assertPassedThrough(nextClosed())
    }

    @Test
    fun 서버가_먼저_기한이_지난_것을_알아도_기록하지_않는다() {
        handler = { awaitCancellation() }
        val timeout = Metadata().apply { put(Metadata.Key.of("grpc-timeout", Metadata.ASCII_STRING_MARSHALLER), "300m") }
        val withServerDeadlineOnly = ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(timeout))

        ClientCalls.futureUnaryCall(withServerDeadlineOnly.newCall(METHOD, CallOptions.DEFAULT), REQUEST)

        assertPassedThrough(nextClosed())
    }

    @Test
    fun 취소_예외를_원인으로_두고_직접_정한_상태는_그대로_나간다() {
        val chosen = listOf(
            Status.CANCELLED.withDescription("직접 쓴 설명"),
            Status.ABORTED,
            Status.UNKNOWN
        )
        chosen.forEach { status ->
            handler = { throw StatusException(status.withCause(CancellationException("취소"))) }

            val received = failedCall()

            assertThat(received.status.code).isEqualTo(status.code)
            assertThat(received.status.description).isEqualTo(status.description)
            assertThat(errorCodeOf(received)).isNull()
        }
    }

    @Test
    fun 다른_서비스를_부르던_중에_부른_쪽이_떠나면_CANCELLED이고_장애로_남기지_않는다() {
        val nestedCallArrived = CountDownLatch(1)
        handler = { request ->
            if (request == NESTED) {
                nestedCallArrived.countDown()
                awaitCancellation()
            }
            CoroutineClientCalls.unaryRpc(channel, METHOD, NESTED)
        }
        val caller = ClientCalls.futureUnaryCall(channel.newCall(METHOD, CallOptions.DEFAULT), REQUEST)
        assertThat(nestedCallArrived.await(10, TimeUnit.SECONDS)).isTrue()

        caller.cancel(true)

        repeat(2) { assertPassedThrough(nextClosed()) }
    }

    @Test
    fun 정상_응답에는_오류_코드가_없다() {
        assertThat(call()).isEqualTo(REQUEST)

        assertThat(nextClosed().trailers.containsKey(GrpcErrorTrailers.ERROR_CODE)).isFalse()
        assertThat(appender.list).isEmpty()
    }

    @Test
    fun 메시지를_읽을_수_없는_예외도_답을_주고_예외_이름을_남긴다() {
        handler = { throw UnreadableArgumentException() }

        val received = failedCall()

        assertThat(received.status.code).isEqualTo(Status.Code.INVALID_ARGUMENT)
        val event = appender.list.single()
        assertThat(event.level).isEqualTo(Level.WARN)
        assertThat(event.formattedMessage)
            .isEqualTo("${UnreadableArgumentException::class.java.name}: method=test.EchoService/Echo, code=C001")
    }

    private fun assertPassedThrough(call: ClosedCall) {
        assertThat(call.callCancelled).isTrue()
        assertThat(call.status.code).isEqualTo(Status.Code.CANCELLED)
        assertThat(call.trailers.containsKey(GrpcErrorTrailers.ERROR_CODE)).isFalse()
        assertThat(appender.list).isEmpty()
    }

    private fun failedCall(): StatusRuntimeException =
        catchThrowableOfType(StatusRuntimeException::class.java) { call() }

    private fun call(): String = ClientCalls.blockingUnaryCall(
        channel, METHOD, CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS), REQUEST
    )

    private fun errorCodeOf(received: StatusRuntimeException): String? = received.trailers?.get(GrpcErrorTrailers.ERROR_CODE)

    private fun nextClosed(): ClosedCall = checkNotNull(closed.poll(10, TimeUnit.SECONDS))

    private fun codeOverHttp(failure: Exception): String = (responseOverHttp(failure).body as ApiResponse<*>).code

    private fun responseOverHttp(failure: Exception): ResponseEntity<*> {
        val method = checkNotNull(ExceptionHandlerMethodResolver(GlobalExceptionHandler::class.java).resolveMethod(failure))
        return method.invoke(GlobalExceptionHandler(), failure) as ResponseEntity<*>
    }

    private fun closeRecorder() = object : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> = next.startCall(
            object : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                override fun close(status: Status, trailers: Metadata) {
                    closed.add(ClosedCall(status, trailers, isCancelled))
                    super.close(status, trailers)
                }
            },
            headers
        )
    }

    private data class ClosedCall(val status: Status, val trailers: Metadata, val callCancelled: Boolean)

    private class TestErrorCode(override val status: HttpStatus) : ErrorCode {
        override val code = "TST001"
        override val message = "업무 메시지"
    }

    class Departure(val caller: Future<String>, val channel: ManagedChannel, val server: Server)

    private class UnreadableArgumentException : IllegalArgumentException() {
        override val message: String
            get() = throw IllegalStateException("메시지를 읽을 수 없음")
    }

    private object TextMarshaller : MethodDescriptor.Marshaller<String> {
        override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())
        override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    companion object {
        private const val SERVICE = "test.EchoService"
        private const val REQUEST = "request"
        private const val NESTED = "nested"
        private const val DUPLICATED_VALUE = "buyer@example.com"
        private val TRAILER_KEY: Metadata.Key<String> = Metadata.Key.of("x-trailer", Metadata.ASCII_STRING_MARSHALLER)
        private val METHOD: MethodDescriptor<String, String> = MethodDescriptor.newBuilder(TextMarshaller, TextMarshaller)
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Echo"))
            .build()

        private fun uniqueViolation(): DataIntegrityViolationException {
            val message = "Duplicate entry '$DUPLICATED_VALUE' for key 'users.uk_email'"
            val sql = SQLException(message, "23000", 1062)
            return DataIntegrityViolationException(
                message,
                ConstraintViolationException(
                    message, sql, "insert into users", ConstraintViolationException.ConstraintKind.UNIQUE, "users.uk_email"
                )
            )
        }

        private fun otherConstraintViolation() =
            DataIntegrityViolationException("Column 'name' cannot be null", SQLException("Column 'name' cannot be null", "23000", 1048))

        private fun foreignKeyViolation(): DataIntegrityViolationException {
            val message = "Cannot add or update a child row: a foreign key constraint fails"
            return DataIntegrityViolationException(
                message,
                ConstraintViolationException(
                    message, SQLException(message, "23000", 1452), "insert into refunds",
                    ConstraintViolationException.ConstraintKind.OTHER, "fk_refunds_order"
                )
            )
        }

        private fun answerFromAnotherService() = StatusRuntimeException(
            Status.NOT_FOUND.withDescription("상대의 설명"), Metadata().apply { put(TRAILER_KEY, "상대의 값") }
        )

        @JvmStatic
        fun answersFromAnotherService(): List<Exception> = listOf(
            answerFromAnotherService(),
            Status.NOT_FOUND.asException(),
            Status.NOT_FOUND.withDescription("상대의 설명").asRuntimeException(),
            Status.UNKNOWN.withDescription("상대의 설명").asRuntimeException(),
            Status.UNKNOWN.withDescription("상대의 설명").asException(Metadata().apply { put(TRAILER_KEY, "상대의 값") })
        )

        @JvmStatic
        fun cancellations(): List<Named<suspend (String) -> String>> = listOf(
            cancelledBy("그대로 던짐") { throw CancellationException("취소") },
            cancelledBy("StatusException을 품음") {
                throw CancellationException("취소", Status.CANCELLED.asException())
            },
            cancelledBy("StatusRuntimeException을 품음") {
                throw CancellationException("취소", Status.CANCELLED.asRuntimeException())
            },
            cancelledBy("안쪽에 상태를 품음") {
                throw CancellationException("취소", RuntimeException("조회 실패", Status.CANCELLED.asException()))
            },
            cancelledBy("시간 제한 초과") { withTimeout(50) { awaitCancellation() } },
            cancelledBy("취소된 Future") { CompletableFuture<String>().apply { cancel(true) }.get() },
            cancelledBy("끝난 코루틴 범위") { CoroutineScope(Job().apply { cancel() }).async { it }.await() },
            cancelledBy("일을 거절하는 스레드 풀") {
                withContext(Executor { throw RejectedExecutionException("가득 참") }.asCoroutineDispatcher()) { it }
            }
        )

        private fun cancelledBy(name: String, handler: suspend (String) -> String): Named<suspend (String) -> String> =
            Named.of(name, handler)

        @JvmStatic
        fun departures(): List<Named<(Departure) -> Unit>> = listOf(
            departure("부른 쪽이 직접 취소") { it.caller.cancel(true) },
            departure("연결이 끊김") { it.channel.shutdownNow() },
            departure("서버의 shutdownNow") { it.server.shutdownNow() }
        )

        private fun departure(name: String, leave: (Departure) -> Unit): Named<(Departure) -> Unit> = Named.of(name, leave)

        @JvmStatic
        fun failures(): List<Exception> = listOf(
            BusinessException(CommonErrorCode.FORBIDDEN),
            BusinessException(CommonErrorCode.INTERNAL_ERROR),
            IllegalArgumentException("잘못된 값"),
            IllegalStateException("잘못된 상태"),
            uniqueViolation(),
            otherConstraintViolation(),
            foreignKeyViolation(),
            DuplicateKeyException("중복"),
            DataAccessResourceFailureException("연결 실패"),
            NullPointerException("없음")
        )

        @JvmStatic
        fun unexpectedFailures(): List<Throwable> = listOf(
            DataAccessResourceFailureException("연결 실패"),
            otherConstraintViolation(),
            StackOverflowError("깊은 호출")
        )
    }
}
