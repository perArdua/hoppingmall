package com.hoppingmall.order.order.service

import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.idempotency.IdempotencyTxRecorder
import com.hoppingmall.idempotency.PendingIdempotency
import com.hoppingmall.order.cartItem.domain.CartItem
import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.config.OrderMetrics
import com.hoppingmall.order.order.dto.request.OrderCreateRequest
import com.hoppingmall.order.order.exception.OrderCartChangedException
import com.hoppingmall.order.order.exception.OrderReservationFencedException
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.PaymentCommandPort
import com.hoppingmall.order.port.ProductInfo
import com.hoppingmall.order.port.ProductQueryPort
import com.hoppingmall.order.support.MySqlJpaTestSupport
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal

@Import(
    OrderCommandServiceImpl::class,
    ReservationFence::class,
    OrderCreateFenceScenarios.TestConfig::class
)
abstract class OrderCreateFenceScenarios : MySqlJpaTestSupport() {

    @Autowired
    protected lateinit var orderCommandService: OrderCommandServiceImpl

    @Autowired
    protected lateinit var fence: ReservationFence

    @MockitoBean
    protected lateinit var cartItemRepository: CartItemRepository

    @MockitoBean
    protected lateinit var productQueryPort: ProductQueryPort

    @MockitoBean
    protected lateinit var inventoryCommandPort: InventoryCommandPort

    @MockitoBean
    protected lateinit var paymentCommandPort: PaymentCommandPort

    @MockitoBean
    protected lateinit var orderMetrics: OrderMetrics

    @MockitoBean
    protected lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @MockitoBean
    protected lateinit var idempotencyTxRecorder: IdempotencyTxRecorder

    @BeforeEach
    fun stubCartClaim() {
        whenever(cartItemRepository.deleteUnchanged(any(), any(), any())).thenReturn(1)
    }

    @AfterEach
    fun clearRequestContext() {
        IdempotencyRequestContext.clear()
    }

    protected fun openClaimByCommitRequest() {
        IdempotencyRequestContext.open(
            PendingIdempotency("scoped-key", "POST", "/api/v1/orders", "fingerprint", 24)
        )
    }

    protected fun stubCartOfTwoProducts() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L))).thenReturn(
            listOf(cartItem(id = 1L, productId = 100L, quantity = 2), cartItem(id = 2L, productId = 200L, quantity = 1))
        )
        whenever(productQueryPort.findProductsByIds(listOf(100L, 200L))).thenReturn(
            listOf(productInfo(100L), productInfo(200L))
        )
        whenever(inventoryCommandPort.batchReserveStock(listOf(100L to 2, 200L to 1)))
            .thenReturn(mapOf(100L to FIRST_RESERVATION, 200L to SECOND_RESERVATION))
    }

    protected fun createOrder() = orderCommandService.createOrder(BUYER_ID, OrderCreateRequest(cartItemIds = listOf(1L, 2L)))

    protected fun fenceRows(): List<Map<String, Any>> =
        jdbcTemplate.queryForList("SELECT reservation_id, decision FROM reservation_fence ORDER BY reservation_id")

    protected fun orderCount(): Int = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Int::class.java)!!

    protected fun orderItemReservationIds(): List<String> =
        jdbcTemplate.queryForList("SELECT reservation_id FROM order_items ORDER BY product_id", String::class.java)

    private fun cartItem(id: Long, productId: Long, quantity: Int): CartItem {
        val cartItem = CartItem.create(
            buyerId = BUYER_ID,
            productId = productId,
            productName = "상품-$productId",
            productPrice = BigDecimal("25000"),
            productImageUrl = null,
            quantity = quantity
        )
        ReflectionTestUtils.setField(cartItem, "id", id)
        return cartItem
    }

    private fun productInfo(id: Long) = ProductInfo(id = id, name = "상품-$id", price = BigDecimal("25000"), sellerId = 5L)

    @TestConfiguration(proxyBeanMethods = false)
    class TestConfig {
        @Bean
        fun transactionTemplate(transactionManager: PlatformTransactionManager): TransactionTemplate =
            TransactionTemplate(transactionManager)
    }

    companion object {
        const val BUYER_ID = 10L
        const val FIRST_RESERVATION = "11111111-1111-1111-1111-111111111111"
        const val SECOND_RESERVATION = "22222222-2222-2222-2222-222222222222"
    }
}

@DisplayName("주문 생성 fence MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class OrderCreateFenceMySqlIntegrationTest : OrderCreateFenceScenarios() {

    @Test
    fun 주문이_커밋되면_예약마다_LINKED_행이_하나씩_함께_남는다() {
        stubCartOfTwoProducts()

        createOrder()

        assertThat(orderCount()).isEqualTo(1)
        assertThat(orderItemReservationIds()).containsExactly(FIRST_RESERVATION, SECOND_RESERVATION)
        assertThat(fenceRows().map { it["reservation_id"] to it["decision"] }).containsExactly(
            FIRST_RESERVATION to ReservationFence.LINKED,
            SECOND_RESERVATION to ReservationFence.LINKED
        )
        verify(inventoryCommandPort, never()).cancelReservations(any())
    }

    @Test
    fun 예약_하나가_이미_ABORTED면_주문은_ORD009로_끝나고_주문과_나머지_LINKED는_남지_않으며_예약을_모두_취소한다() {
        openClaimByCommitRequest()
        stubCartOfTwoProducts()
        fence.decide(SECOND_RESERVATION)

        assertThatThrownBy { createOrder() }
            .isInstanceOfSatisfying(OrderReservationFencedException::class.java) {
                assertThat(it.errorCode.code).isEqualTo("ORD009")
            }

        assertThat(orderCount()).isZero()
        assertThat(orderItemReservationIds()).isEmpty()
        assertThat(fenceRows().map { it["reservation_id"] to it["decision"] }).containsExactly(
            FIRST_RESERVATION to ReservationFence.ABORTED,
            SECOND_RESERVATION to ReservationFence.ABORTED
        )
        verify(inventoryCommandPort).cancelReservations(listOf(FIRST_RESERVATION, SECOND_RESERVATION))
    }

    @Test
    fun 예약_하나가_이미_다른_주문에_LINKED면_주문은_ORD009로_끝나고_그_예약은_취소하지_않는다() {
        stubCartOfTwoProducts()
        fence.link(listOf(SECOND_RESERVATION))

        assertThatThrownBy { createOrder() }
            .isInstanceOf(OrderReservationFencedException::class.java)

        assertThat(orderCount()).isZero()
        assertThat(fenceRows().map { it["reservation_id"] to it["decision"] }).containsExactly(
            FIRST_RESERVATION to ReservationFence.ABORTED,
            SECOND_RESERVATION to ReservationFence.LINKED
        )
        verify(inventoryCommandPort).cancelReservations(listOf(FIRST_RESERVATION))
    }

    @Test
    fun 주문_저장이_실패하면_LINKED는_남지_않고_예약마다_ABORTED를_남긴_뒤_그_예약을_취소한다() {
        stubCartOfTwoProducts()
        whenever(cartItemRepository.deleteUnchanged(any(), any(), any())).thenReturn(0)

        assertThatThrownBy { createOrder() }
            .isInstanceOf(OrderCartChangedException::class.java)

        assertThat(orderCount()).isZero()
        assertThat(fenceRows().map { it["reservation_id"] to it["decision"] }).containsExactly(
            FIRST_RESERVATION to ReservationFence.ABORTED,
            SECOND_RESERVATION to ReservationFence.ABORTED
        )
        verify(inventoryCommandPort).cancelReservations(listOf(FIRST_RESERVATION, SECOND_RESERVATION))
    }
}
