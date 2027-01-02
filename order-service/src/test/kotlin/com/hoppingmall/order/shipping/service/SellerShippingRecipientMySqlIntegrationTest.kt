package com.hoppingmall.order.shipping.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.shipping.domain.Shipping
import com.hoppingmall.order.shipping.domain.repository.ShippingRepository
import com.hoppingmall.order.shipping.exception.ShippingAccessDeniedException
import com.hoppingmall.order.support.MySqlJpaTestSupport
import com.hoppingmall.order.support.advanceTo
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal

@DisplayName("판매자 배송 조회의 구매자 정보 노출 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class SellerShippingRecipientMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var shippingRepository: ShippingRepository

    private val objectMapper = ObjectMapper()
        .registerKotlinModule()
        .registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

    private val service by lazy { ShippingQueryServiceImpl(shippingRepository, orderItemRepository, orderRepository, refundRepository) }

    @BeforeEach
    fun cleanShippings() {
        jdbcTemplate.update("DELETE FROM shippings")
    }

    @Test
    fun 판매자는_배송할_주문에서만_받는_사람_정보를_받고_구매자_id는_받지_않는다() {
        listOf(OrderStatus.PAID, OrderStatus.SHIPPED).forEach { status ->
            val (orderId, shippingId) = saveShippedOrder(status)

            listOf(
                json(service.getShippingByOrderId(orderId, SELLER_ID, false)),
                json(service.getShipping(shippingId, SELLER_ID, false))
            ).forEach { response ->
                assertThat(response.path("recipient_name").asText()).describedAs("status=%s", status).isEqualTo("홍길동")
                assertThat(response.path("recipient_phone").asText()).isEqualTo("010-1234-5678")
                assertThat(response.path("recipient_address").asText()).isEqualTo("서울시 강남구 테헤란로 1")
                assertThat(response.has("buyer_id")).isTrue()
                assertThat(response.path("buyer_id").isNull).describedAs("status=%s", status).isTrue()
                assertThat(response.path("tracking_number").asText()).isEqualTo("1234567890")
            }
        }
    }

    @Test
    fun 판매자는_배송이_끝났거나_취소_환불된_주문의_받는_사람_정보와_구매자_id를_받지_않는다() {
        listOf(
            OrderStatus.DELIVERED,
            OrderStatus.CANCEL_REQUESTED,
            OrderStatus.CANCEL_FAILED,
            OrderStatus.CANCELLED,
            OrderStatus.REFUNDED
        ).forEach { status ->
            val (orderId, shippingId) = saveShippedOrder(status)

            listOf(
                json(service.getShippingByOrderId(orderId, SELLER_ID, false)),
                json(service.getShipping(shippingId, SELLER_ID, false))
            ).forEach { response ->
                RECIPIENT_FIELDS.forEach { field ->
                    assertThat(response.has(field)).isTrue()
                    assertThat(response.path(field).isNull).describedAs("status=%s field=%s", status, field).isTrue()
                }
                assertThat(response.path("buyer_id").isNull).describedAs("status=%s", status).isTrue()
                assertThat(response.path("status").asText()).isNotBlank()
                assertThat(response.path("tracking_number").asText()).isEqualTo("1234567890")
            }
        }
    }

    @Test
    fun 구매자_본인과_관리자는_상태와_상관없이_구매자_id와_받는_사람_정보를_그대로_받는다() {
        val (orderId, shippingId) = saveShippedOrder(OrderStatus.DELIVERED)

        listOf(
            json(service.getShippingByOrderId(orderId, BUYER_ID, false)),
            json(service.getShipping(shippingId, BUYER_ID, false)),
            json(service.getShippingByOrderId(orderId, ADMIN_ID, true)),
            json(service.getShipping(shippingId, ADMIN_ID, true))
        ).forEach { response ->
            assertThat(response.path("buyer_id").asLong()).isEqualTo(BUYER_ID)
            assertThat(response.path("recipient_name").asText()).isEqualTo("홍길동")
            assertThat(response.path("recipient_phone").asText()).isEqualTo("010-1234-5678")
            assertThat(response.path("recipient_address").asText()).isEqualTo("서울시 강남구 테헤란로 1")
        }
    }

    @Test
    fun 그_주문에_자기_상품이_없는_판매자는_403이다() {
        val (orderId, shippingId) = saveShippedOrder(OrderStatus.SHIPPED)

        assertThatThrownBy { service.getShippingByOrderId(orderId, OTHER_SELLER_ID, false) }
            .isInstanceOf(ShippingAccessDeniedException::class.java)
        assertThatThrownBy { service.getShipping(shippingId, OTHER_SELLER_ID, false) }
            .isInstanceOf(ShippingAccessDeniedException::class.java)
    }

    private fun json(value: Any): JsonNode = objectMapper.valueToTree(value)

    private fun saveShippedOrder(status: OrderStatus): Pair<Long, Long> {
        val order = Order.create(buyerId = BUYER_ID, totalAmount = BigDecimal("1000"))
        PATHS.getValue(status).forEach { order.advanceTo(it) }
        if (status == OrderStatus.REFUNDED) order.completeRefund()
        val orderId = orderRepository.save(order).id!!
        orderItemRepository.save(
            OrderItem.create(
                orderId = orderId,
                sellerId = SELLER_ID,
                productId = 100L,
                productName = "상품",
                productPrice = BigDecimal("1000"),
                quantity = 1
            )
        )
        val shippingId = shippingRepository.save(
            Shipping.create(
                orderId = orderId,
                buyerId = BUYER_ID,
                carrierName = "CJ대한통운",
                trackingNumber = "1234567890",
                recipientName = "홍길동",
                recipientPhone = "010-1234-5678",
                recipientAddress = "서울시 강남구 테헤란로 1"
            )
        ).id!!
        return orderId to shippingId
    }

    companion object {
        private const val BUYER_ID = 10L
        private const val SELLER_ID = 20L
        private const val OTHER_SELLER_ID = 30L
        private const val ADMIN_ID = 1L
        private val RECIPIENT_FIELDS = listOf("recipient_name", "recipient_phone", "recipient_address")

        private val PATHS = mapOf(
            OrderStatus.PAID to listOf(OrderStatus.PAYING, OrderStatus.PAID),
            OrderStatus.SHIPPED to listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.SHIPPED),
            OrderStatus.DELIVERED to listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED),
            OrderStatus.REFUNDED to listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED),
            OrderStatus.CANCELLED to listOf(OrderStatus.PAYING, OrderStatus.CANCELLED),
            OrderStatus.CANCEL_REQUESTED to listOf(OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED),
            OrderStatus.CANCEL_FAILED to listOf(
                OrderStatus.PAYING, OrderStatus.PAID, OrderStatus.CANCEL_REQUESTED, OrderStatus.CANCEL_FAILED
            )
        )
    }
}
