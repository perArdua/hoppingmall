package com.hoppingmall.order.internal

import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.refund.config.RefundPolicyConfig
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.support.advanceTo
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.function.Supplier

@DisplayName("끝난 예약 확인이 읽는 프로퍼티")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class InternalOrderQueryServicePropertiesTest {

    private val orderRepository: OrderRepository = mock()
    private val orderItemRepository: OrderItemRepository = mock()
    private val contextRunner = ApplicationContextRunner()
        .withBean(OrderRepository::class.java, Supplier { orderRepository })
        .withBean(OrderItemRepository::class.java, Supplier { orderItemRepository })
        .withBean(RefundItemRepository::class.java, Supplier { mock<RefundItemRepository>() })
        .withUserConfiguration(RefundPolicyConfig::class.java, InternalOrderQueryService::class.java)

    @Test
    fun 보관_일수는_order_terminal_retention_days를_따르고_없으면_30일이다() {
        givenHeld(cancelledOrder(1L, daysAgo = 2), cancelledOrder(2L, daysAgo = 29), cancelledOrder(3L, daysAgo = 31))

        assertThat(terminalWith()).containsExactly("rsv-3")
        assertThat(terminalWith("order.terminal.retention-days=3")).containsExactly("rsv-2", "rsv-3")
    }

    @Test
    fun 환불_기한은_order_refund_설정을_따르고_없으면_석_달이다() {
        givenHeld(deliveredOrder(1L, daysAgo = 40), deliveredOrder(2L, daysAgo = 80), deliveredOrder(3L, daysAgo = 150))

        assertThat(terminalWith()).containsExactly("rsv-3")
        assertThat(terminalWith("order.refund.seller-fault-window-months=1")).containsExactly("rsv-2", "rsv-3")
    }

    private fun terminalWith(vararg properties: String): List<String> {
        var terminal: List<String> = emptyList()
        contextRunner.withPropertyValues(*properties).run { context ->
            terminal = context.getBean(InternalOrderQueryService::class.java).checkTerminal(listOf("rsv-1")).terminal
        }
        return terminal
    }

    private fun givenHeld(vararg orders: Order) {
        whenever(orderRepository.findAllById(any())).thenReturn(orders.toList())
        whenever(orderItemRepository.findByReservationIdIn(any())).thenReturn(
            orders.map {
                OrderItem.create(
                    orderId = it.id!!, sellerId = 7L, productId = 100L, productName = "상품",
                    productPrice = BigDecimal("1000"), quantity = 1, reservationId = "rsv-${it.id}"
                )
            }
        )
    }

    private fun cancelledOrder(id: Long, daysAgo: Long): Order = order(id, daysAgo, OrderStatus.CANCELLED)

    private fun deliveredOrder(id: Long, daysAgo: Long): Order =
        order(id, daysAgo, OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED)
            .also { ReflectionTestUtils.setField(it, "deliveredAt", LocalDateTime.now().minusDays(daysAgo)) }

    private fun order(id: Long, daysAgo: Long, vararg path: OrderStatus): Order {
        val order = Order.create(buyerId = 1L, totalAmount = BigDecimal("1000"))
        path.forEach { order.advanceTo(it) }
        order.updatedAt = LocalDateTime.now().minusDays(daysAgo)
        ReflectionTestUtils.setField(order, "id", id)
        return order
    }
}
