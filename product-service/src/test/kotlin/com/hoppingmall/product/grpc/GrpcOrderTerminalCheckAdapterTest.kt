package com.hoppingmall.product.grpc

import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.TerminalCheckRequest
import com.hoppingmall.order.grpc.TerminalCheckResponse
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.Deadline
import io.grpc.ManagedChannel
import io.grpc.MethodDescriptor
import io.grpc.Server
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

@DisplayName("GrpcOrderTerminalCheckAdapter")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class GrpcOrderTerminalCheckAdapterTest {

    private val serverName = InProcessServerBuilder.generateName()
    private val server: Server = InProcessServerBuilder.forName(serverName).directExecutor().addService(AnsweringService()).build().start()
    private val channel: ManagedChannel = InProcessChannelBuilder.forName(serverName).directExecutor().build()

    @AfterEach
    fun tearDown() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    @Test
    fun 채널에_기본_기한이_없어도_부를_때마다_새로_5초_기한을_건다() {
        val remainingMillis = mutableListOf<Long>()
        val stub = OrderQueryServiceGrpc.newBlockingStub(channel).withInterceptors(DeadlineRecorder { deadline ->
            remainingMillis.add(deadline.timeRemaining(TimeUnit.MILLISECONDS))
        })
        val adapter = GrpcOrderTerminalCheckAdapter(stub)

        adapter.check(listOf("r-1"))
        Thread.sleep(600)
        adapter.check(listOf("r-1"))

        assertThat(remainingMillis).hasSize(2).allSatisfy { assertThat(it).isBetween(4_500L, 5_000L) }
    }

    private class DeadlineRecorder(private val record: (Deadline) -> Unit) : ClientInterceptor {
        override fun <ReqT, RespT> interceptCall(
            method: MethodDescriptor<ReqT, RespT>,
            callOptions: CallOptions,
            next: Channel
        ): ClientCall<ReqT, RespT> {
            callOptions.deadline?.let(record)
            return next.newCall(method, callOptions)
        }
    }

    private class AnsweringService : OrderQueryServiceGrpc.OrderQueryServiceImplBase() {
        override fun checkOrdersTerminal(request: TerminalCheckRequest, responseObserver: StreamObserver<TerminalCheckResponse>) {
            responseObserver.onNext(TerminalCheckResponse.getDefaultInstance())
            responseObserver.onCompleted()
        }
    }
}
