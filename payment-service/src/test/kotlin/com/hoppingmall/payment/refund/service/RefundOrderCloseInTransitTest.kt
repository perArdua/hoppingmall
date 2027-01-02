package com.hoppingmall.payment.refund.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.order.grpc.OrderCommandServiceGrpc
import com.hoppingmall.payment.grpc.GrpcOrderCommandAdapter
import com.hoppingmall.payment.port.BreakerRecord
import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.payment.port.OrderCloseAnswerServer
import com.hoppingmall.payment.port.OrderCloseAnswerServer.Companion.closed
import com.hoppingmall.payment.port.OrderCommandPort
import com.hoppingmall.payment.port.TcpRelay
import com.hoppingmall.payment.port.record
import com.hoppingmall.payment.refund.domain.RefundEventLog
import com.hoppingmall.payment.refund.domain.repository.RefundEventLogRepository
import com.hoppingmall.payment.refund.dto.event.RefundCompletedEvent
import com.hoppingmall.payment.refund.dto.event.RefundItemEvent
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration
import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

@DisplayName("오가는 도중에 잘못된 주문 닫기와 다시 온 환불 완료 이벤트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RefundOrderCloseInTransitTest {

    enum class Trouble(val status: Status.Code, val reachesOrder: Boolean) {
        CONNECTION_REFUSED(Status.Code.UNAVAILABLE, false),
        CONNECTION_RESET_WHILE_WAITING(Status.Code.UNAVAILABLE, true),
        NO_ANSWER_WITHIN_DEADLINE(Status.Code.DEADLINE_EXCEEDED, true),
        ENDED_WITHOUT_ANSWER(Status.Code.CANCELLED, true),
        OLD_ORDER_SERVICE_WITHOUT_THE_METHOD(Status.Code.UNIMPLEMENTED, false)
    }

    private val order = OrderCloseAnswerServer()
    private val withoutCommands: Server = NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0)).build().start()
    private var relay = TcpRelay(order.port)
    private val relayPort = relay.port
    private val channel: ManagedChannel = NettyChannelBuilder.forAddress("127.0.0.1", relayPort).usePlaintext().build()
    private val released = CountDownLatch(1)

    private val eventLog = RefundEventLog(eventId = "refund-completed-1", eventType = "REFUND_COMPLETED", refundId = 1L, orderId = ORDER_ID)
    private val eventLogs = mock<RefundEventLogRepository> { on { findByEventIdWithSteps(any()) }.thenReturn(eventLog) }
    private val inventory: InventoryCommandPort = mock()
    private val event = RefundCompletedEvent(
        eventId = "refund-completed-1", refundId = 1L, orderId = ORDER_ID, paymentId = 200L, buyerId = 300L,
        refundAmount = BigDecimal("10000"), pointRefundAmount = BigDecimal.ZERO, isFullRefund = true, couponId = null,
        items = listOf(RefundItemEvent(productId = 101L, quantity = 1, refundPrice = BigDecimal("10000")))
    )

    private val contextRunner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withConfiguration(AutoConfigurations.of(AopAutoConfiguration::class.java, CircuitBreakerAutoConfiguration::class.java))
        .withBean(
            OrderCommandServiceGrpc.OrderCommandServiceBlockingStub::class.java,
            Supplier { OrderCommandServiceGrpc.newBlockingStub(channel) }
        )
        .withUserConfiguration(GrpcOrderCommandAdapter::class.java)

    @AfterEach
    fun close() {
        released.countDown()
        channel.shutdownNow()
        relay.close()
        order.close()
        withoutCommands.shutdownNow()
    }

    @ParameterizedTest
    @EnumSource(Trouble::class)
    fun 한_번만_보내고_서킷이_실패로_세며_다시_온_이벤트가_주문_닫기만_다시_보낸다(trouble: Trouble) {
        contextRunner.run { context ->
            val breaker = context.getBean(CircuitBreakerRegistry::class.java).circuitBreaker("order-command")
            val consumer = RefundCompletionConsumer(
                eventLogs, mock(), inventory, context.getBean(OrderCommandPort::class.java), mock(), ObjectMapper()
            )
            start(trouble)

            val thrown = catchThrowable { consumer.processRefundCompletion(event) }

            assertThat(thrown).isInstanceOf(StatusRuntimeException::class.java)
            assertThat(Status.fromThrowable(thrown).code).isEqualTo(trouble.status)
            assertThat(order.received).hasSize(if (trouble.reachesOrder) 1 else 0)
            assertThat(breaker.record().copy(slow = 0)).isEqualTo(BreakerRecord(failed = 1))
            assertThat(eventLog.isStepCompleted(RefundEventLog.ORDER_CANCELLED)).isFalse()

            recover()
            consumer.processRefundCompletion(event)

            assertThat(order.received.map { it.targetId }).containsExactly(ORDER_ID)
            assertThat(eventLog.isStepCompleted(RefundEventLog.ORDER_CANCELLED)).isTrue()
            verify(inventory, times(1)).increaseStock(any(), any(), any())
        }
    }

    private fun start(trouble: Trouble) {
        when (trouble) {
            Trouble.CONNECTION_REFUSED -> relay.close()
            Trouble.CONNECTION_RESET_WHILE_WAITING -> order.answers { relay.dropConnections() }
            Trouble.NO_ANSWER_WITHIN_DEADLINE -> order.answers { released.await(60, TimeUnit.SECONDS) }
            Trouble.ENDED_WITHOUT_ANSWER -> order.answers { it.onCompleted() }
            Trouble.OLD_ORDER_SERVICE_WITHOUT_THE_METHOD -> relay.targetPort = withoutCommands.port
        }
    }

    private fun recover() {
        relay.close()
        relay = TcpRelay(order.port, relayPort)
        await().atMost(Duration.ofSeconds(20)).until {
            channel.resetConnectBackoff()
            channel.getState(true) == ConnectivityState.READY && relay.connectionsAccepted() > 0
        }
        order.answers(closed(already = true))
    }

    private companion object {
        const val ORDER_ID = 100L
    }
}
