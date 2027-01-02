package com.hoppingmall.order.order.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.OrderShippingAddress
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.dto.request.OrderStatusUpdateRequest
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.service.OrderCommandService
import com.hoppingmall.order.order.service.OrderQueryService
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.service.ShippingCommandServiceImpl
import com.hoppingmall.order.support.MySqlJpaTestSupport
import com.hoppingmall.order.support.confirmedStockWindow
import com.hoppingmall.order.support.paidPaymentQueryPort
import com.hoppingmall.order.support.stubTransactionManager
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal

@DisplayName("판매자의 주문 상태 변경 응답 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class SellerOrderStatusUpdateResponseMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val objectMapper = ObjectMapper()
        .registerKotlinModule()
        .registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    private val controller by lazy {
        OrderController(
            mock<OrderCommandService>(),
            mock<OrderQueryService>(),
            ShippingCommandServiceImpl(
                shippingRepository, orderRepository, orderItemRepository, mock<RefundRepository>(), mock<TransactionalEventPublisher>(), ObjectMapper(),
                paidPaymentQueryPort(), confirmedStockWindow(), stubTransactionManager()
            )
        )
    }

    @BeforeEach
    fun cleanShippings() {
        jdbcTemplate.update("DELETE FROM shippings")
    }

    @Test
    fun 판매자가_발송으로_바꾸면_자기_항목과_배송지만_받고_구매자_id와_주문_전체_금액은_받지_않는다() {
        val orderId = savePaidOrderWithShipping()

        val data = change(orderId, SELLER_ID, "SELLER", OrderStatus.SHIPPED)

        assertThat(data.path("status").asText()).isEqualTo("SHIPPED")
        assertThat(data.has("buyer_id")).isFalse()
        assertThat(data.has("total_amount")).isFalse()
        assertThat(data.path("seller_total_amount").decimalValue()).isEqualByComparingTo("3000")
        assertThat(data.path("items").map { it.path("seller_id").asLong() }).containsExactly(SELLER_ID)
        assertThat(data.path("shipping_address").path("recipient_name").asText()).isEqualTo("홍길동")
        assertThat(data.path("shipping_address").path("recipient_phone").asText()).isEqualTo("010-1234-5678")
    }

    @Test
    fun 판매자가_배송_완료로_바꾸면_배송지도_받지_않는다() {
        val orderId = savePaidOrderWithShipping()
        change(orderId, SELLER_ID, "SELLER", OrderStatus.SHIPPED)

        val data = change(orderId, SELLER_ID, "SELLER", OrderStatus.DELIVERED)

        assertThat(data.path("status").asText()).isEqualTo("DELIVERED")
        assertThat(data.has("buyer_id")).isFalse()
        assertThat(data.path("shipping_address").isNull).isTrue()
        assertThat(data.path("items").map { it.path("seller_id").asLong() }).containsExactly(SELLER_ID)
    }

    @Test
    fun 관리자가_바꾸면_지금처럼_주문_전체와_구매자_id와_배송지를_받는다() {
        val orderId = savePaidOrderWithShipping()
        change(orderId, ADMIN_ID, "ADMIN", OrderStatus.SHIPPED)

        val data = change(orderId, ADMIN_ID, "ADMIN", OrderStatus.DELIVERED)

        assertThat(data.path("buyer_id").asLong()).isEqualTo(BUYER_ID)
        assertThat(data.path("total_amount").decimalValue()).isEqualByComparingTo("8000")
        assertThat(data.path("items").map { it.path("seller_id").asLong() }).containsExactlyInAnyOrder(SELLER_ID, OTHER_SELLER_ID)
        assertThat(data.path("shipping_address").path("recipient_name").asText()).isEqualTo("홍길동")
    }

    @Test
    fun 배송_완료로_바꾸면_배송과_주문에_같은_도착_시각이_저장된다() {
        val orderId = savePaidOrderWithShipping()
        change(orderId, SELLER_ID, "SELLER", OrderStatus.SHIPPED)
        change(orderId, SELLER_ID, "SELLER", OrderStatus.DELIVERED)

        val stored = jdbcTemplate.queryForMap(
            "SELECT CAST(o.delivered_at AS CHAR) AS order_time, CAST(s.delivered_at AS CHAR) AS shipping_time " +
                "FROM orders o JOIN shippings s ON s.order_id = o.id WHERE o.id = ?",
            orderId
        )

        assertThat(stored["shipping_time"]).isNotNull().isEqualTo(stored["order_time"])
    }

    private fun change(orderId: Long, userId: Long, role: String, target: OrderStatus): JsonNode {
        val response = TransactionTemplate(transactionManager).execute {
            controller.updateOrderStatus(UserPrincipal.of(userId, role), orderId, OrderStatusUpdateRequest(status = target))
        }!!
        return objectMapper.valueToTree<JsonNode>(response.body).path("data")
    }

    private fun savePaidOrderWithShipping(): Long {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("8000"), shippingAddress = address())
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)
        val orderId = orderRepository.save(order).id!!
        listOf(SELLER_ID to "3000", OTHER_SELLER_ID to "5000").forEachIndexed { index, (sellerId, price) ->
            orderItemRepository.save(
                OrderItem.create(
                    orderId = orderId,
                    sellerId = sellerId,
                    productId = 100L + index,
                    productName = "상품$index",
                    productPrice = BigDecimal(price),
                    quantity = 1
                )
            )
        }
        shippingRepository.save(
            Shipping.create(
                orderId = orderId,
                buyerId = BUYER_ID,
                carrierName = "CJ대한통운",
                trackingNumber = "TRK-$orderId",
                recipientName = "홍길동",
                recipientPhone = "010-1234-5678",
                recipientAddress = "서울시 강남구 테헤란로 1"
            )
        )
        return orderId
    }

    private fun address() = OrderShippingAddress(
        recipientName = "홍길동",
        recipientPhone = "010-1234-5678",
        zipCode = "06236",
        address = "서울시 강남구 테헤란로 1",
        addressDetail = "101호",
        deliveryMemo = "문 앞"
    )

    companion object {
        private const val BUYER_ID = 10L
        private const val SELLER_ID = 20L
        private const val OTHER_SELLER_ID = 30L
        private const val ADMIN_ID = 1L
    }
}
