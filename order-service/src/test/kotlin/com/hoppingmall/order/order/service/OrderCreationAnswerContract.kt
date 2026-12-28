package com.hoppingmall.order.order.service

import com.hoppingmall.order.cartItem.domain.CartItem
import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.port.CalleeOutcome
import com.hoppingmall.order.port.CalleeOutcome.ConnectionLost
import com.hoppingmall.order.port.CalleeOutcome.Failed
import com.hoppingmall.order.port.CalleeOutcome.NoAnswer
import com.hoppingmall.order.port.CalleeOutcome.NoContent
import com.hoppingmall.order.port.CalleeOutcome.Refused
import com.hoppingmall.order.port.CalleeOutcome.Reserved
import com.hoppingmall.order.port.CalleeOutcome.TemporarilyUnavailable
import com.hoppingmall.order.port.CommandKind
import com.hoppingmall.order.port.ProductInfo
import com.hoppingmall.order.port.Refusal
import com.hoppingmall.order.support.OrderCommandCallerMySqlTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.post
import java.math.BigDecimal

@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
abstract class OrderCreationAnswerContract : OrderCommandCallerMySqlTestSupport() {

    @Autowired
    private lateinit var cartItemRepository: CartItemRepository

    private var cartItemA = 0L
    private var cartItemB = 0L

    enum class NotReserved(val answer: BuyerAnswer, val sent: Int, vararg val outcomes: CalleeOutcome) {
        SOLD_OUT(OUT_OF_STOCK, 1, Refused(Refusal.SOLD_OUT)),
        BUSY(ORDER_BUSY, 1, Refused(Refusal.BUSY)),
        BUDGET_EXCEEDED(ORDER_BUSY, 1, Refused(Refusal.BUDGET_EXCEEDED)),
        REQUEST_KEY_REUSED(ALREADY_IN_PROGRESS, 1, Refused(Refusal.REQUEST_KEY_REUSED)),
        INVALID_STATE(ALREADY_IN_PROGRESS, 1, Refused(Refusal.INVALID_STATE)),
        DUPLICATE_RESOURCE(ALREADY_IN_PROGRESS, 1, Refused(Refusal.DUPLICATE_RESOURCE)),
        INVALID_QUANTITY(INTERNAL_ERROR, 1, Refused(Refusal.INVALID_QUANTITY)),
        MALFORMED_REQUEST_KEY(INTERNAL_ERROR, 1, Refused(Refusal.MALFORMED_REQUEST_KEY)),
        INVENTORY_NOT_FOUND(INTERNAL_ERROR, 1, Refused(Refusal.INVENTORY_NOT_FOUND)),
        MALFORMED_REQUEST(INTERNAL_ERROR, 1, Refused(Refusal.MALFORMED_REQUEST)),
        CALLER_NOT_TRUSTED(INTERNAL_ERROR, 1, Refused(Refusal.CALLER_NOT_TRUSTED)),
        FAILED(INTERNAL_ERROR, 1, Failed),
        TEMPORARILY_UNAVAILABLE(INTERNAL_ERROR, 1, TemporarilyUnavailable),
        NO_CONTENT(INTERNAL_ERROR, 1, NoContent),
        CONNECTION_LOST_TWICE(INTERNAL_ERROR, 2, ConnectionLost),
        NO_ANSWER_TWICE(INTERNAL_ERROR, 2, NoAnswer),
        SOLD_OUT_WHEN_RESENT(OUT_OF_STOCK, 2, ConnectionLost, Refused(Refusal.SOLD_OUT)),
        BUSY_WHEN_RESENT(ORDER_BUSY, 2, ConnectionLost, Refused(Refusal.BUSY))
    }

    @BeforeEach
    fun fillCart() {
        whenever(productQueryPort.findProductsByIds(listOf(PRODUCT_A, PRODUCT_B))).thenReturn(
            listOf(PRODUCT_A, PRODUCT_B).map { ProductInfo(id = it, name = "상품-$it", price = PRICE, sellerId = SELLER_ID) }
        )
        cartItemA = saveCartItem(PRODUCT_A, 2)
        cartItemB = saveCartItem(PRODUCT_B, 3)
    }

    @Test
    fun 예약되면_201과_상품마다의_예약_id를_가진_주문이고_예약은_한_번만_보낸다() {
        inventoryCallee.willAnswer(CommandKind.RESERVE, Reserved(mapOf(PRODUCT_A to "rsv-a", PRODUCT_B to "rsv-b")))

        val answer = answerOf(placeOrder("key-1"))

        assertThat(answer.status).isEqualTo(201)
        assertThat(reservationsOfOrderItems()).isEqualTo(mapOf(PRODUCT_A to "rsv-a", PRODUCT_B to "rsv-b"))
        assertThat(inventoryCallee.received.single().items).containsExactlyInAnyOrder(PRODUCT_A to 2, PRODUCT_B to 3)
    }

    @Test
    fun 연결이_끊겨_다시_보낸_예약이_받아들여지면_구매자는_201만_본다() {
        inventoryCallee.willAnswer(CommandKind.RESERVE, ConnectionLost, Reserved(mapOf(PRODUCT_A to "rsv-a", PRODUCT_B to "rsv-b")))

        assertThat(answerOf(placeOrder("key-1")).status).isEqualTo(201)

        assertThat(commandsReceived).containsExactly(CommandKind.RESERVE, CommandKind.RESERVE)
        assertThat(inventoryCallee.received.map { it.requestKey }.distinct()).hasSize(1)
        assertThat(reservationsOfOrderItems()).isEqualTo(mapOf(PRODUCT_A to "rsv-a", PRODUCT_B to "rsv-b"))
    }

    @ParameterizedTest
    @EnumSource(NotReserved::class)
    fun 예약하지_못하면_이유에_맞는_답을_주고_주문을_남기지_않으며_같은_멱등_키로_다시_주문하면_같은_예약_요청_키로_다시_보낸다(case: NotReserved) {
        inventoryCallee.willAnswer(CommandKind.RESERVE, *case.outcomes)

        val answer = answerOf(placeOrder("key-1"))

        assertThat(answer).isEqualTo(case.answer)
        assertThat(commandsReceived).hasSize(case.sent).containsOnly(CommandKind.RESERVE)
        assertThat(ordersCount()).isZero()
        assertThat(cartItemRepository.count()).isEqualTo(2)

        val requestKeys = inventoryCallee.received.map { it.requestKey }.toSet()
        forgetEarlierCalls()

        assertThat(answerOf(placeOrder("key-1")).status).isEqualTo(201)
        assertThat(requestKeys).isEqualTo(setOf(inventoryCallee.received.single().requestKey))
        assertThat(ordersCount()).isEqualTo(1)
    }

    @Test
    fun 받는_쪽에_닿지_못하거나_서킷이_열려_있으면_500_S001이고_주문을_남기지_않는다() {
        inventoryCallee.refusesConnections()
        assertThat(answerOf(placeOrder("key-1"))).isEqualTo(INTERNAL_ERROR)
        inventoryCallee.forgetEverything()

        inventoryBreaker.transitionToOpenState()
        assertThat(answerOf(placeOrder("key-2"))).isEqualTo(INTERNAL_ERROR)

        assertThat(inventoryCallee.received).isEmpty()
        assertThat(ordersCount()).isZero()
    }

    @Test
    fun 예약_id가_빠진_답도_주문이_만들어지고_그_상품은_예약_id_없이_남는다() {
        inventoryCallee.willAnswer(CommandKind.RESERVE, Reserved(mapOf(PRODUCT_A to "rsv-a")))

        assertThat(answerOf(placeOrder("key-1")).status).isEqualTo(201)

        assertThat(reservationsOfOrderItems()).isEqualTo(mapOf(PRODUCT_A to "rsv-a", PRODUCT_B to null))
    }

    enum class CancelAnswer(val outcome: CalleeOutcome) {
        DONE(CalleeOutcome.Done),
        BUSY(Refused(Refusal.BUSY)),
        FAILED(Failed),
        CONNECTION_LOST(ConnectionLost)
    }

    @ParameterizedTest
    @EnumSource(CancelAnswer::class)
    fun 예약한_사이에_장바구니가_바뀌면_예약_취소를_한_번_보내고_취소의_답과_상관없이_409_ORD017을_준다(cancel: CancelAnswer) {
        inventoryCallee.willAnswer(
            CommandKind.RESERVE,
            CalleeOutcome.After({ cartItemRepository.deleteById(cartItemB) }, Reserved(mapOf(PRODUCT_A to "rsv-a", PRODUCT_B to "rsv-b")))
        )
        inventoryCallee.willAnswer(CommandKind.CANCEL, cancel.outcome)

        assertThat(answerOf(placeOrder("key-1"))).isEqualTo(CART_CHANGED)

        assertThat(commandsReceived).containsExactly(CommandKind.RESERVE, CommandKind.CANCEL)
        assertThat(inventoryCallee.received.last().reservationIds).containsExactlyInAnyOrder("rsv-a", "rsv-b")
        assertThat(ordersCount()).isZero()
    }

    private fun placeOrder(idempotencyKey: String): MvcResult = mockMvc.post("/api/v1/orders") {
        header("Idempotency-Key", idempotencyKey)
        header("X-User-Id", BUYER_ID)
        contentType = MediaType.APPLICATION_JSON
        content = """
            {"cart_item_ids":[$cartItemA,$cartItemB],
             "shipping_address":{"recipient_name":"홍길동","recipient_phone":"010-1234-5678","zip_code":"12345","address":"서울"},
             "expected_prices":[{"cart_item_id":$cartItemA,"product_price":10000},{"cart_item_id":$cartItemB,"product_price":10000}]}
        """.trimIndent()
    }.andReturn()

    private fun saveCartItem(productId: Long, quantity: Int): Long = cartItemRepository.save(
        CartItem.create(
            buyerId = BUYER_ID,
            productId = productId,
            productName = "상품-$productId",
            productPrice = PRICE,
            productImageUrl = null,
            quantity = quantity
        )
    ).id!!

    private fun ordersCount(): Int = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Int::class.java)!!

    private fun reservationsOfOrderItems(): Map<Long, String?> =
        jdbcTemplate.query("SELECT product_id, reservation_id FROM order_items") { rs, _ -> rs.getLong(1) to rs.getString(2) }.toMap()

    companion object {
        private val PRICE = BigDecimal("10000.00")
        private val OUT_OF_STOCK = BuyerAnswer(409, "ORD007", "재고가 부족합니다.")
        private val ORDER_BUSY = BuyerAnswer(429, "ORD008", "주문이 몰려 처리할 수 없습니다. 잠시 후 다시 시도해주세요.", "1")
        private val ALREADY_IN_PROGRESS = BuyerAnswer(409, "IDEM002", "동일한 요청이 처리 중입니다. 잠시 후 다시 시도해 주세요.")
        private val INTERNAL_ERROR = BuyerAnswer(500, "S001", "서버 내부 오류입니다.")
        private val CART_CHANGED = BuyerAnswer(409, "ORD017", "이미 주문되었거나 바뀐 장바구니입니다. 장바구니를 다시 확인한 뒤 주문해주세요.")
    }
}
