package com.hoppingmall.order.internal

import com.hoppingmall.order.grpc.CloseOrderResponse.OutcomeCase
import com.hoppingmall.order.grpc.OrderCommandServer
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.support.OrderMySqlServiceTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@DisplayName("주문 닫기가 주문 행을 잠그고 쓰는 값 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderCloseMySqlIntegrationTest : OrderMySqlServiceTestSupport() {

    enum class Transport { HTTP, GRPC }

    @Autowired
    private lateinit var internalOrderController: InternalOrderController

    @Autowired
    private lateinit var internalOrderCloseService: InternalOrderCloseService

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    private lateinit var server: OrderCommandServer

    @BeforeEach
    fun setUp() {
        listOf("refund_items", "refunds", "shippings").forEach { jdbcTemplate.update("DELETE FROM $it") }
        server = OrderCommandServer(internalOrderCloseService)
    }

    @AfterEach
    fun stopServer() = server.close()

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 주문과_준비_중인_배송을_함께_닫는다(transport: Transport) {
        val orderId = saveOrder("PAID", shipping = "PREPARING", fullRefund = true)

        assertThat(caller(transport).close(orderId)).isEqualTo(CallerAnswer.Closed)

        assertThat(orderStatus(orderId)).isEqualTo("REFUNDED")
        assertThat(shippingStatus(orderId)).isEqualTo("CANCELLED")
    }

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 이미_떠난_배송은_건드리지_않는다(transport: Transport) {
        val orderId = saveOrder("SHIPPED", shipping = "IN_TRANSIT", fullRefund = true)

        assertThat(caller(transport).close(orderId)).isEqualTo(CallerAnswer.Closed)

        assertThat(orderStatus(orderId)).isEqualTo("REFUNDED")
        assertThat(shippingStatus(orderId)).isEqualTo("IN_TRANSIT")
    }

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 지워진_전체_환불은_완료된_환불로_치지_않는다(transport: Transport) {
        val orderId = saveOrder("PAID", shipping = "PREPARING", fullRefund = true)
        jdbcTemplate.update("UPDATE refunds SET deleted_at = NOW(6) WHERE order_id = ?", orderId)

        assertThat(caller(transport).close(orderId)).isEqualTo(CallerAnswer.Refused("RFD014"))

        assertThat(orderStatus(orderId)).isEqualTo("PAID")
        assertThat(shippingStatus(orderId)).isEqualTo("PREPARING")
    }

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 배송을_취소하지_못하면_주문도_닫히지_않는다(transport: Transport) {
        val orderId = saveOrder("PAID", shipping = "PREPARING", fullRefund = true)
        jdbcTemplate.execute("RENAME TABLE shippings TO shippings_away")

        val answer = try {
            caller(transport).close(orderId)
        } finally {
            jdbcTemplate.execute("RENAME TABLE shippings_away TO shippings")
        }

        assertThat(answer).isEqualTo(CallerAnswer.Failed)
        assertThat(orderStatus(orderId)).isEqualTo("PAID")
    }

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 잠금을_기다리는_동안_결제가_끝나면_취소하지_않고_RFD014로_거절한다(transport: Transport) {
        val orderId = saveOrder("PAYING")

        val answers = closeWhileLocked(transport, orderId, calls = 1) {
            jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId)
        }

        assertThat(answers).containsExactly(CallerAnswer.Refused("RFD014"))
        assertThat(orderStatus(orderId)).isEqualTo("PAID")
    }

    @ParameterizedTest
    @EnumSource(Transport::class)
    fun 같은_주문을_동시에_두_번_닫아도_두_번_다_닫혔다고_답한다(transport: Transport) {
        val orderId = saveOrder("PAID", shipping = "PREPARING", fullRefund = true)

        val answers = closeWhileLocked(transport, orderId, calls = 2) {}

        assertThat(answers).containsExactly(CallerAnswer.Closed, CallerAnswer.Closed)
        assertThat(orderStatus(orderId)).isEqualTo("REFUNDED")
        assertThat(shippingStatus(orderId)).isEqualTo("CANCELLED")
    }

    @Test
    fun 같은_주문을_동시에_두_번_닫으면_뒤에_온_쪽이_이미_닫힘을_듣는다() {
        val orderId = saveOrder("PAID", fullRefund = true)

        val answers = whileLocked(orderId, calls = 2, change = {}) { server.close(orderId) }

        assertThat(answers.map { it.outcomeCase }).containsOnly(OutcomeCase.CLOSED)
        assertThat(answers.map { it.closed.already }).containsExactlyInAnyOrder(false, true)
    }

    private fun closeWhileLocked(transport: Transport, orderId: Long, calls: Int, change: () -> Unit): List<CallerAnswer> {
        val caller = caller(transport)
        return whileLocked(orderId, calls, change) { caller.close(orderId) }
    }

    private fun <T> whileLocked(orderId: Long, calls: Int, change: () -> Unit, close: () -> T): List<T> {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = executor.submit {
            transactionTemplate.executeWithoutResult {
                jdbcTemplate.queryForList("SELECT id FROM orders WHERE id = ? FOR UPDATE", orderId)
                change()
                held.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
        }
        assertThat(held.await(20, TimeUnit.SECONDS)).isTrue()

        val closing = List(calls) { executor.submit(Callable { close() }) }
        awaitWaiting(calls, closing)
        release.countDown()
        holder.get(30, TimeUnit.SECONDS)
        return closing.map { it.get(30, TimeUnit.SECONDS) }
    }

    private fun awaitWaiting(transactions: Int, pending: List<Future<*>>) {
        val deadline = System.currentTimeMillis() + 15_000L
        while (System.currentTimeMillis() < deadline) {
            if (waitingTransactions() >= transactions) return
            assertThat(pending).noneMatch { it.isDone }
            Thread.sleep(10)
        }
        throw AssertionError("닫기 ${transactions}건이 15초 안에 orders 잠금을 기다리지 않았다")
    }

    private fun waitingTransactions(): Int =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits",
            Int::class.java
        )!!

    private fun caller(transport: Transport): OrderCommandCaller = when (transport) {
        Transport.HTTP -> HttpOrderCommandCaller(internalOrderController)
        Transport.GRPC -> GrpcOrderCommandCaller(server)
    }

    private fun saveOrder(status: String, shipping: String? = null, fullRefund: Boolean = false): Long {
        val orderId = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("30000"))).id!!
        jdbcTemplate.update("UPDATE orders SET status = ? WHERE id = ?", status, orderId)
        shipping?.let {
            shippingRepository.saveAndFlush(
                Shipping.create(
                    orderId = orderId, buyerId = BUYER_ID, carrierName = "택배", trackingNumber = "T-$orderId",
                    recipientName = "받는 사람", recipientPhone = "010-0000-0000", recipientAddress = "서울"
                )
            )
            jdbcTemplate.update("UPDATE shippings SET status = ? WHERE order_id = ?", it, orderId)
        }
        if (fullRefund) {
            refundRepository.saveAndFlush(OrderCommandEntryContract.refund(full = true, completed = true, orderId = orderId))
        }
        return orderId
    }

    private fun orderStatus(orderId: Long): String =
        jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String::class.java, orderId)!!

    private fun shippingStatus(orderId: Long): String =
        jdbcTemplate.queryForObject("SELECT status FROM shippings WHERE order_id = ?", String::class.java, orderId)!!

    companion object {
        private const val BUYER_ID = 31L
    }
}
