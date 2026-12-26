package com.hoppingmall.common.grpc

import io.grpc.BindableService
import io.grpc.Channel
import io.grpc.ClientInterceptors
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.ServerServiceDefinition
import io.grpc.kotlin.ServerCalls
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.ClientCalls
import io.grpc.stub.MetadataUtils
import io.opentelemetry.api.trace.Span
import org.assertj.core.api.Assertions.assertThat
import org.slf4j.MDC
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

class RequestContextTestServer(vararg outerInterceptors: ServerInterceptor) : AutoCloseable {

    var coroutineHandler: suspend (String) -> String = { it }
    var blockingHandler: (String) -> String = { it }
    val receivedHeaders = ConcurrentLinkedQueue<Metadata>()
    val callbackThreads: ExecutorService = Executors.newFixedThreadPool(CALLBACK_THREADS)

    private val server: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
        .executor(callbackThreads)
        .addService(
            ServerInterceptors.interceptForward(
                BindableService { definition() },
                headerRecorder(),
                *outerInterceptors,
                GrpcRequestContextServerInterceptor(SERVICE_NAME)
            )
        )
        .build()
        .start()

    private val rawChannel: ManagedChannel =
        NettyChannelBuilder.forAddress("127.0.0.1", server.port).usePlaintext().build()

    val channel: Channel = ClientInterceptors.intercept(rawChannel, GrpcRequestContextClientInterceptor())

    fun callWithHeaders(vararg headers: Pair<Metadata.Key<String>, String>, method: MethodDescriptor<String, String> = COROUTINE): String {
        val metadata = Metadata().apply { headers.forEach { (key, value) -> put(key, value) } }
        val attached = ClientInterceptors.intercept(rawChannel, MetadataUtils.newAttachHeadersInterceptor(metadata))
        return call(attached, method)
    }

    fun callWithMdc(mdc: Map<String, String>, method: MethodDescriptor<String, String> = COROUTINE): String {
        MDC.setContextMap(mdc)
        try {
            return call(channel, method)
        } finally {
            MDC.clear()
        }
    }

    fun call(over: Channel, method: MethodDescriptor<String, String>): String =
        ClientCalls.blockingUnaryCall(
            over, method, io.grpc.CallOptions.DEFAULT.withDeadlineAfter(20, TimeUnit.SECONDS), "request"
        )

    fun finishCalls() {
        rawChannel.shutdown()
        assertThat(rawChannel.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
        server.shutdown()
        assertThat(server.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
    }

    override fun close() {
        rawChannel.shutdownNow()
        server.shutdownNow()
        callbackThreads.shutdownNow()
    }

    private fun definition(): ServerServiceDefinition = ServerServiceDefinition.builder(SERVICE)
        .addMethod(ServerCalls.unaryServerMethodDefinition(EmptyCoroutineContext, COROUTINE) { coroutineHandler(it) })
        .addMethod(BLOCKING, io.grpc.stub.ServerCalls.asyncUnaryCall { request, observer ->
            val answer = runCatching { blockingHandler(request) }
            answer.onSuccess {
                observer.onNext(it)
                observer.onCompleted()
            }.onFailure { observer.onError(it) }
        })
        .build()

    private fun headerRecorder() = object : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>
        ): ServerCall.Listener<ReqT> {
            receivedHeaders.add(headers)
            return next.startCall(call, headers)
        }
    }

    private object TextMarshaller : MethodDescriptor.Marshaller<String> {
        override fun stream(value: String): InputStream = ByteArrayInputStream(value.toByteArray())
        override fun parse(stream: InputStream): String = stream.readBytes().decodeToString()
    }

    companion object {
        const val SERVICE_NAME = "callee-service"
        const val CALLBACK_THREADS = 4
        private const val SERVICE = "test.RequestContextService"
        val COROUTINE: MethodDescriptor<String, String> = method("Coroutine")
        val BLOCKING: MethodDescriptor<String, String> = method("Blocking")

        fun currentMdc(): Map<String, String> = MDC.getCopyOfContextMap().orEmpty()

        fun requestMdc(): Map<String, String> {
            val mdc = currentMdc()
            assertThat(listOf(mdc["traceId"], mdc["spanId"]))
                .isEqualTo(Span.current().spanContext.let { listOf(it.traceId, it.spanId) })
            return mdc - "spanId"
        }

        private fun method(name: String): MethodDescriptor<String, String> =
            MethodDescriptor.newBuilder(TextMarshaller, TextMarshaller)
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, name))
                .build()
    }
}
