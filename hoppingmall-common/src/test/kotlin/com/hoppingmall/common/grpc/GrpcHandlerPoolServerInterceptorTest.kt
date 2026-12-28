package com.hoppingmall.common.grpc

import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.Context
import io.grpc.ForwardingServerCallListener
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
import io.grpc.StatusRuntimeException
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthCheckResponse
import io.grpc.health.v1.HealthCheckResponse.ServingStatus
import io.grpc.health.v1.HealthGrpc
import io.grpc.kotlin.ServerCalls
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.protobuf.services.HealthStatusManager
import io.grpc.stub.ClientCalls
import io.grpc.stub.StreamObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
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
import org.slf4j.MDC
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext

@DisplayName("gRPC 처리 코드가 도는 풀")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcHandlerPoolServerInterceptorTest {

    private val pools = GrpcHandlerPools(listOf(GrpcHandlerPool("command", COMMAND_THREADS, COMMAND)))
    private val commandPool = pools.executors.getValue("command")
    private val defaultPool = pools.executors.getValue(GrpcHandlerPools.DEFAULT_POOL)
    private val started = ConcurrentLinkedQueue<String>()
    private val finished = ConcurrentLinkedQueue<String>()
    private val entered = Semaphore(0)
    private val cancelledOnServer = Semaphore(0)
    private val halfClosedOnServer = Semaphore(0)
    private val release = CountDownLatch(1)
    private val queueTimes = ConcurrentLinkedQueue<Pair<String, Long>>()
    private var query: suspend (String) -> String = { Thread.currentThread().name }
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        pools.recordQueueTimes { pool, nanos -> queueTimes.add(pool to nanos) }
        val service = ServerServiceDefinition.builder(SERVICE)
            .addMethod(ServerCalls.unaryServerMethodDefinition(EmptyCoroutineContext, COMMAND) { command(it) })
            .addMethod(ServerCalls.unaryServerMethodDefinition(Dispatchers.Default, QUERY) { query(it) })
            .addMethod(
                ServerCalls.clientStreamingServerMethodDefinition(EmptyCoroutineContext, UPLOAD) { requests ->
                    val beforeFirstRequest = Thread.currentThread().name
                    requests.collect { }
                    beforeFirstRequest
                }
            )
            .build()
        server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
            .addService(
                ServerInterceptors.interceptForward(
                    service,
                    cancelRecorder(),
                    GrpcRequestContextServerInterceptor("callee-service"),
                    GrpcServerExceptionMappingInterceptor(),
                    GrpcHandlerPoolServerInterceptor(pools)
                )
            )
            .addService(
                ServerInterceptors.interceptForward(
                    HealthStatusManager().healthService, cancelRecorder(), GrpcHandlerPoolServerInterceptor(pools)
                )
            )
            .build()
            .start()
        channel = NettyChannelBuilder.forAddress("127.0.0.1", server.port).usePlaintext().build()
    }

    @AfterEach
    fun tearDown() {
        release.countDown()
        channel.shutdownNow()
        server.shutdownNow()
        assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
        pools.shutdown()
        pools.executors.values.forEach { assertThat(it.awaitTermination(10, TimeUnit.SECONDS)).isTrue() }
    }

    @Test
    fun 이름을_댄_메서드는_그_풀에서_나머지는_기본_풀에서_돈다() {
        release.countDown()

        assertThat(call(COMMAND, "명령")).startsWith("grpc-handler-command-")
        assertThat(call(QUERY)).startsWith("grpc-handler-default-")
    }

    @Test
    fun 기본_디스패처의_스레드가_모두_막혀도_답한다() {
        val threads = maxOf(2, Runtime.getRuntime().availableProcessors())
        val blocked = CountDownLatch(threads)
        repeat(threads) {
            Dispatchers.Default.asExecutor().execute {
                blocked.countDown()
                release.await(60, TimeUnit.SECONDS)
            }
        }
        assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue()

        assertThat(call(QUERY)).startsWith("grpc-handler-default-")
        query = { withContext(Dispatchers.IO) { "IO" } }
        assertThat(call(QUERY)).isEqualTo("IO")
    }

    @Test
    fun 명령_풀이_모두_막혀도_다른_메서드와_health는_답하고_명령은_크기만큼만_함께_돈다() {
        val calls = fillCommandPool() + send("하나 더")
        awaitQueued(commandPool, 1)

        assertThat(call(QUERY)).startsWith("grpc-handler-default-")
        assertThat(health()).isEqualTo(ServingStatus.SERVING)
        assertThat(started.toList()).hasSize(COMMAND_THREADS)
        assertThat(commandPool.activeCount).isEqualTo(COMMAND_THREADS)

        release.countDown()
        assertThat(calls.map { it.get(10, TimeUnit.SECONDS) }).allMatch { it.startsWith("grpc-handler-command-") }
        assertThat(finished).hasSize(COMMAND_THREADS + 1)
    }

    @Test
    fun 기본_풀이_모두_막혀도_명령은_돈다() {
        query = {
            entered.release()
            release.await(60, TimeUnit.SECONDS)
            it
        }
        repeat(defaultPool.maximumPoolSize) { ClientCalls.futureUnaryCall(channel.newCall(QUERY, CallOptions.DEFAULT), "조회") }
        assertThat(entered.tryAcquire(defaultPool.maximumPoolSize, 10, TimeUnit.SECONDS)).isTrue()

        val command = send("명령")

        assertThat(entered.tryAcquire(10, TimeUnit.SECONDS)).isTrue()
        release.countDown()
        assertThat(command.get(10, TimeUnit.SECONDS)).startsWith("grpc-handler-command-")
    }

    @Test
    fun 호출_하나는_대기열에_한_번만_선다() {
        query = { "요청을 모두 받음: ${halfClosedOnServer.tryAcquire(10, TimeUnit.SECONDS)}" }

        repeat(CALLS) { assertThat(call(QUERY)).isEqualTo("요청을 모두 받음: true") }

        awaitIdle(defaultPool)
        assertThat(defaultPool.completedTaskCount).isEqualTo(CALLS.toLong())
    }

    @Test
    fun 스레드를_기다리다_시한이_지난_호출은_바로_답을_받고_일하지_않는다() {
        fillCommandPool()

        val status = statusOf { call(COMMAND, "늦음", CallOptions.DEFAULT.withDeadlineAfter(300, TimeUnit.MILLISECONDS)) }

        assertThat(status).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        assertThat(commandPool.activeCount).isEqualTo(COMMAND_THREADS)
        awaitCancelledOnServer(1)
        release.countDown()
        awaitIdle(commandPool)
        assertThat(started.toList()).hasSize(COMMAND_THREADS).doesNotContain("늦음")
    }

    @Test
    fun 스레드를_기다리다_부른_쪽이_그만둔_호출은_일하지_않는다() {
        fillCommandPool()
        val context = Context.current().withCancellation()
        val waiting = context.call { send("취소") }
        awaitQueued(commandPool, 1)

        context.cancel(null)

        assertThat(statusOf { waiting.get(10, TimeUnit.SECONDS) }).isEqualTo(Status.Code.CANCELLED)
        awaitCancelledOnServer(1)
        release.countDown()
        awaitIdle(commandPool)
        assertThat(started.toList()).hasSize(COMMAND_THREADS).doesNotContain("취소")
    }

    @Test
    fun 줄에서_기다린_시간을_호출마다_한_번_풀_이름과_함께_남긴다() {
        query = {
            val elsewhere = withContext(Dispatchers.IO) { Thread.currentThread().name }
            delay(5)
            elsewhere
        }
        repeat(CALLS) { call(QUERY) }
        awaitIdle(defaultPool)
        assertThat(queueTimes.map { it.first }).hasSize(CALLS).containsOnly("default")

        queueTimes.clear()
        val calls = fillCommandPool() + send("기다림")
        awaitQueued(commandPool, 1)
        Thread.sleep(300)
        assertThat(queueTimes.map { it.first }).hasSize(COMMAND_THREADS).containsOnly("command")
        release.countDown()
        calls.forEach { it.get(10, TimeUnit.SECONDS) }

        assertThat(queueTimes.map { it.first }).hasSize(COMMAND_THREADS + 1).containsOnly("command")
        assertThat(waitedMillis()).hasSize(1).allMatch { it in 300..60_000 }
    }

    @Test
    fun 기다리다_시한이_지났거나_그만둔_호출도_차례가_왔을_때_기다린_시간을_남긴다() {
        fillCommandPool()
        val context = Context.current().withCancellation()
        val cancelled = context.call { send("취소") }
        val deadline = CallOptions.DEFAULT.withDeadlineAfter(1, TimeUnit.SECONDS)
        val expired = ClientCalls.futureUnaryCall(channel.newCall(COMMAND, deadline), "늦음")
        awaitQueued(commandPool, 2)
        assertThat(statusOf { expired.get(10, TimeUnit.SECONDS) }).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        context.cancel(null)
        assertThat(statusOf { cancelled.get(10, TimeUnit.SECONDS) }).isEqualTo(Status.Code.CANCELLED)
        awaitCancelledOnServer(2)
        Thread.sleep(300)
        assertThat(queueTimes).hasSize(COMMAND_THREADS)

        release.countDown()
        awaitIdle(commandPool)

        assertThat(started.toList()).hasSize(COMMAND_THREADS)
        assertThat(queueTimes).hasSize(COMMAND_THREADS + 2)
        assertThat(waitedMillis()).hasSize(2).allMatch { it in 300..60_000 }
    }

    @Test
    fun 시간을_남기다_실패해도_호출은_답을_받는다() {
        pools.recordQueueTimes { _, _ -> throw IllegalStateException("지표 실패") }

        assertThat(call(QUERY)).startsWith("grpc-handler-default-")
    }

    @Test
    fun 시한이_없는_호출은_자리가_날_때까지_기다렸다가_돈다() {
        fillCommandPool()
        val waiting = send("시한 없음")
        awaitQueued(commandPool, 1)
        Thread.sleep(200)
        assertThat(waiting.isDone).isFalse()

        release.countDown()

        assertThat(waiting.get(10, TimeUnit.SECONDS)).startsWith("grpc-handler-command-")
    }

    @Test
    fun 도는_중에_부른_쪽이_그만두거나_시한이_지나도_인터럽트_없이_같은_스레드에서_끝까지_돈다() {
        val seen = ConcurrentLinkedQueue<String>()
        val done = CountDownLatch(2)
        query = {
            val thread = Thread.currentThread()
            entered.release()
            val released = release.await(60, TimeUnit.SECONDS)
            val undisturbed = released && thread === Thread.currentThread() && !thread.isInterrupted
            seen.add(if (undisturbed) thread.name else "방해 받음")
            done.countDown()
            it
        }
        val context = Context.current().withCancellation()
        val cancelled = context.call { ClientCalls.futureUnaryCall(channel.newCall(QUERY, CallOptions.DEFAULT), "취소") }
        val expired = ClientCalls.futureUnaryCall(
            channel.newCall(QUERY, CallOptions.DEFAULT.withDeadlineAfter(500, TimeUnit.MILLISECONDS)), "시한"
        )
        assertThat(entered.tryAcquire(2, 10, TimeUnit.SECONDS)).isTrue()

        context.cancel(null)
        assertThat(statusOf { cancelled.get(10, TimeUnit.SECONDS) }).isEqualTo(Status.Code.CANCELLED)
        assertThat(statusOf { expired.get(10, TimeUnit.SECONDS) }).isEqualTo(Status.Code.DEADLINE_EXCEEDED)
        awaitCancelledOnServer(2)
        assertThat(seen).isEmpty()
        release.countDown()

        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue()
        assertThat(seen.toList()).hasSize(2).allSatisfy { assertThat(it).startsWith("grpc-handler-default-") }
    }

    @Test
    fun 처리_스레드에_요청의_추적_값이_있고_끝난_뒤에는_없다() {
        query = { MDC.get("traceId") + "/" + MDC.get("service") }

        val seen = call(QUERY)

        assertThat(seen).matches("[0-9a-f]{32}/callee-service")
        awaitIdle(defaultPool)
        val everyThread = CountDownLatch(defaultPool.maximumPoolSize)
        val leftOver = (1..defaultPool.maximumPoolSize).map {
            CompletableFuture.supplyAsync({
                everyThread.countDown()
                everyThread.await(10, TimeUnit.SECONDS)
                MDC.getCopyOfContextMap().orEmpty()
            }, defaultPool)
        }.map { it.get(10, TimeUnit.SECONDS) }
        assertThat(leftOver).allMatch { it.isEmpty() }
    }

    @Test
    fun 다른_디스패처에_다녀와도_다시_그_풀에서_돈다() {
        query = {
            val elsewhere = withContext(Dispatchers.IO) { Thread.currentThread().name }
            elsewhere + "/" + Thread.currentThread().name
        }

        assertThat(call(QUERY)).startsWith("DefaultDispatcher-worker-").contains("/grpc-handler-default-")
    }

    @Test
    fun 요청을_여러_번_받는_메서드는_첫_요청_전부터_풀에서_돈다() {
        val answer = CompletableFuture<String>()
        val requests = ClientCalls.asyncClientStreamingCall(
            channel.newCall(UPLOAD, CallOptions.DEFAULT),
            object : StreamObserver<String> {
                override fun onNext(value: String) { answer.complete(value) }
                override fun onError(t: Throwable) { answer.completeExceptionally(t) }
                override fun onCompleted() = Unit
            }
        )
        requests.onNext("요청")
        requests.onCompleted()

        assertThat(answer.get(10, TimeUnit.SECONDS)).startsWith("grpc-handler-default-")
    }

    @Test
    fun 끝나거나_실패하거나_그만둔_호출은_모두_닫히고_도는_호출로_남지_않는다() {
        val starts = ConcurrentHashMap<String, AtomicInteger>()
        val threads = ConcurrentHashMap.newKeySet<String>()
        query = { request ->
            starts.computeIfAbsent(request) { AtomicInteger() }.incrementAndGet()
            threads.add(Thread.currentThread().name)
            when (request.substringBefore("-")) {
                "막힘" -> Thread.sleep(5)
                "IO" -> withContext(Dispatchers.IO) { Thread.sleep(2) }
                "쉼" -> delay(5)
                "실패" -> throw IllegalArgumentException("실패")
            }
            threads.add(Thread.currentThread().name)
            request
        }
        val calls = (1..MIXED_CALLS).map { number ->
            val request = "${KINDS[number % KINDS.size]}-$number"
            val options = if (number % 3 == 0) CallOptions.DEFAULT.withDeadlineAfter(number % 20L, TimeUnit.MILLISECONDS) else CallOptions.DEFAULT
            ClientCalls.futureUnaryCall(channel.newCall(QUERY, options), request).also { if (number % 3 == 1) it.cancel(true) }
        }

        val answers = calls.map { call -> statusOf { call.get(10, TimeUnit.SECONDS) } }

        assertThat(answers).contains(Status.Code.OK, Status.Code.INVALID_ARGUMENT, Status.Code.CANCELLED)
        await { pools.openCalls().isEmpty() }
        assertThat(starts.values.map { it.get() }).containsOnly(1)
        assertThat(threads).allMatch { it.startsWith("grpc-handler-default-") }
    }

    @Test
    fun 도는_호출과_기다리는_호출을_풀마다_센다() {
        val calls = fillCommandPool() + send("하나 더")
        awaitQueued(commandPool, 1)

        assertThat(pools.openCalls()).isEqualTo(mapOf("command" to COMMAND_THREADS + 1))

        release.countDown()
        calls.forEach { it.get(10, TimeUnit.SECONDS) }
        await { pools.openCalls().isEmpty() }
    }

    @Test
    fun 닫다가_실패한_호출도_도는_호출로_남지_않는다() {
        val closing = CountDownLatch(1)
        val openWhileClosing = CompletableFuture<Map<String, Int>>()
        val serverCall = object : NoopServerCall<String, String>() {
            override fun getMethodDescriptor() = QUERY
            override fun close(status: Status, trailers: Metadata) {
                openWhileClosing.complete(pools.openCalls())
                closing.countDown()
                throw IllegalStateException("닫기 실패")
            }
        }
        val handler = ServerCalls.unaryServerMethodDefinition(EmptyCoroutineContext, QUERY) { it }.serverCallHandler

        val listener = GrpcHandlerPoolServerInterceptor(pools).interceptCall(serverCall, Metadata(), handler)
        listener.onMessage("요청")
        listener.onHalfClose()

        assertThat(closing.await(10, TimeUnit.SECONDS)).isTrue()
        assertThat(openWhileClosing.get()).isEqualTo(mapOf("default" to 1))
        await { pools.openCalls().isEmpty() }
    }

    @ParameterizedTest
    @EnumSource(AbandonedHealthCall::class)
    fun 취소된_호출을_닫지_않는_자바_서비스는_도는_호출로_세지_않는다(abandoned: AbandonedHealthCall) {
        val answered = CountDownLatch(1)
        val options = if (abandoned == AbandonedHealthCall.WATCH_EXPIRED) {
            CallOptions.DEFAULT.withDeadlineAfter(500, TimeUnit.MILLISECONDS)
        } else {
            CallOptions.DEFAULT
        }
        val call = channel.newCall(abandoned.method, options)
        call.start(
            object : ClientCall.Listener<HealthCheckResponse>() {
                override fun onMessage(message: HealthCheckResponse) = answered.countDown()
            },
            Metadata()
        )
        call.request(2)
        if (abandoned == AbandonedHealthCall.CHECK_CANCELLED_BEFORE_REQUEST) {
            health()
        } else {
            call.sendMessage(HealthCheckRequest.getDefaultInstance())
            call.halfClose()
            assertThat(answered.await(10, TimeUnit.SECONDS)).isTrue()
        }

        if (abandoned != AbandonedHealthCall.WATCH_EXPIRED) call.cancel("그만둠", null)

        awaitCancelledOnServer(1)
        assertThat(pools.openCalls()).isEmpty()
    }

    @Test
    fun 내려간_풀이_거절한_호출은_일하지_않고_C002로_답한다() {
        pools.shutdown()

        val received = catchThrowableOfType(StatusRuntimeException::class.java) { call(COMMAND, "늦게 온 명령") }

        assertThat(received.status.code).isEqualTo(Status.Code.INTERNAL)
        assertThat(received.trailers?.get(GrpcErrorTrailers.ERROR_CODE)).isEqualTo("C002")
        assertThat(started).isEmpty()
    }

    private fun command(request: String): String {
        started.add(request)
        entered.release()
        release.await(60, TimeUnit.SECONDS)
        finished.add(request)
        return Thread.currentThread().name
    }

    private fun fillCommandPool(): List<Future<String>> {
        val calls = (1..COMMAND_THREADS).map { send("막힘-$it") }
        assertThat(entered.tryAcquire(COMMAND_THREADS, 10, TimeUnit.SECONDS)).isTrue()
        return calls
    }

    private fun waitedMillis(): List<Long> =
        queueTimes.drop(COMMAND_THREADS).map { TimeUnit.NANOSECONDS.toMillis(it.second) }

    private fun send(request: String): Future<String> =
        ClientCalls.futureUnaryCall(channel.newCall(COMMAND, CallOptions.DEFAULT), request)

    private fun call(
        method: MethodDescriptor<String, String>,
        request: String = "조회",
        options: CallOptions = CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS)
    ): String = ClientCalls.blockingUnaryCall(channel, method, options, request)

    private fun statusOf(block: () -> Any?): Status.Code = try {
        block()
        Status.Code.OK
    } catch (e: Exception) {
        if (e is CancellationException) Status.Code.CANCELLED else Status.fromThrowable(e).code
    }

    private fun health(): ServingStatus = HealthGrpc.newBlockingStub(channel)
        .withDeadlineAfter(5, TimeUnit.SECONDS)
        .check(HealthCheckRequest.getDefaultInstance())
        .status

    private fun awaitCancelledOnServer(calls: Int) =
        assertThat(cancelledOnServer.tryAcquire(calls, 10, TimeUnit.SECONDS)).isTrue()

    private fun cancelRecorder() = object : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> =
            object : ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT>(next.startCall(call, headers)) {
                override fun onCancel() {
                    super.onCancel()
                    cancelledOnServer.release()
                }

                override fun onHalfClose() {
                    super.onHalfClose()
                    halfClosedOnServer.release()
                }
            }
    }

    private fun awaitQueued(pool: ThreadPoolExecutor, expected: Int) = await { pool.queue.size == expected }

    private fun awaitIdle(pool: ThreadPoolExecutor) = await { pool.activeCount == 0 && pool.queue.isEmpty() }

    private fun await(condition: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < limit) Thread.sleep(5)
        assertThat(condition()).isTrue()
    }

    enum class AbandonedHealthCall(val method: MethodDescriptor<HealthCheckRequest, HealthCheckResponse>) {
        WATCH_CANCELLED(HealthGrpc.getWatchMethod()),
        WATCH_EXPIRED(HealthGrpc.getWatchMethod()),
        CHECK_CANCELLED_BEFORE_REQUEST(HealthGrpc.getCheckMethod())
    }

    private abstract class NoopServerCall<ReqT, RespT> : ServerCall<ReqT, RespT>() {
        override fun request(numMessages: Int) = Unit
        override fun sendHeaders(headers: Metadata) = Unit
        override fun sendMessage(message: RespT) = Unit
        override fun close(status: Status, trailers: Metadata) = Unit
        override fun isCancelled() = false
    }

    private object TextMarshaller : MethodDescriptor.Marshaller<String> {
        override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())
        override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    private companion object {
        const val SERVICE = "test.PoolService"
        const val COMMAND_THREADS = 3
        const val CALLS = 5
        const val MIXED_CALLS = 300
        val KINDS = listOf("바로", "막힘", "IO", "쉼", "실패")
        val COMMAND = method("Command", MethodDescriptor.MethodType.UNARY)
        val QUERY = method("Query", MethodDescriptor.MethodType.UNARY)
        val UPLOAD = method("Upload", MethodDescriptor.MethodType.CLIENT_STREAMING)

        fun method(name: String, type: MethodDescriptor.MethodType): MethodDescriptor<String, String> =
            MethodDescriptor.newBuilder(TextMarshaller, TextMarshaller)
                .setType(type)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
                .build()
    }
}
