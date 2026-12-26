package com.hoppingmall.product.inventory.port

import com.hoppingmall.order.grpc.OrderQueryServiceGrpc
import com.hoppingmall.order.grpc.TerminalCheckRequest
import com.hoppingmall.product.grpc.GrpcOrderTerminalCheckAdapter
import com.hoppingmall.product.grpc.InternalTokenClientInterceptor
import io.grpc.ManagedChannel
import io.grpc.ServerCall
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

class ExpectedTerminalChecks(private val internalToken: String) : AutoCloseable {

    private val callee = GrpcQueryCallee(OrderQueryServiceGrpc.getCheckOrdersTerminalMethod())
    private val channel: ManagedChannel = NettyChannelBuilder.forAddress("127.0.0.1", callee.port)
        .usePlaintext()
        .intercept(InternalTokenClientInterceptor(internalToken))
        .build()
    private val remaining = ConcurrentLinkedQueue<ExpectedCheck>()
    private val mismatches = CopyOnWriteArrayList<Throwable>()

    val adapter = GrpcOrderTerminalCheckAdapter(OrderQueryServiceGrpc.newBlockingStub(channel))

    init {
        callee.repliesWith(::reply)
    }

    fun expect(question: (List<String>) -> Unit, reply: GrpcReply) {
        remaining.add(ExpectedCheck(question, reply))
    }

    fun verify() {
        assertThat(mismatches).isEmpty()
        assertThat(remaining).isEmpty()
    }

    override fun close() {
        channel.shutdownNow()
        callee.close()
    }

    private fun reply(call: ServerCall<ByteArray, ByteArray>) {
        val received = callee.calls.last()
        val expected = remaining.poll()
        val mismatch = catchThrowable {
            assertThat(expected).describedAs("기다리지 않은 요청").isNotNull()
            assertThat(received.header("x-internal-token")).isEqualTo(internalToken)
            expected.question(TerminalCheckRequest.parseFrom(received.message).reservationIdsList.toList())
        }
        if (mismatch == null) {
            expected.reply(call)
        } else {
            mismatches.add(mismatch)
            GrpcQueryCallee.ending(Status.INTERNAL)(call)
        }
    }

    private class ExpectedCheck(val question: (List<String>) -> Unit, val reply: GrpcReply)
}
