package com.hoppingmall.order.order.service

import com.hoppingmall.common.BusinessException
import com.hoppingmall.order.cartItem.domain.CartItem
import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.order.dto.request.OrderCreateRequest
import com.hoppingmall.order.order.dto.request.OrderExpectedPriceRequest
import com.hoppingmall.order.order.dto.response.OrderPriceChange
import com.hoppingmall.order.order.exception.OrderPriceChangedException
import com.hoppingmall.order.port.ProductInfo
import com.hoppingmall.order.port.ProductQueryPort
import com.hoppingmall.order.port.ProductQueryUnavailableException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal

@DisplayName("주문 전 검증")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OrderCreationCheckTest {

    @Mock
    private lateinit var cartItemRepository: CartItemRepository

    @Mock
    private lateinit var productQueryPort: ProductQueryPort

    private lateinit var orderCreationCheck: OrderCreationCheck

    @BeforeEach
    fun setUp() {
        orderCreationCheck = OrderCreationCheck(cartItemRepository, productQueryPort)
    }

    @Test
    fun 검증을_통과하면_읽어_온_장바구니_목록과_상품을_그대로_돌려준다() {
        val rows = threeRows()
        val product100 = product(id = 100L, price = "250.5")
        val product200 = product(id = 200L, price = "1000.50")
        whenever(cartItemRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(rows)
        whenever(productQueryPort.findProductsByIds(listOf(200L, 100L))).thenReturn(listOf(product100, product200))

        val checked = orderCreationCheck.check(BUYER_ID, OrderCreateRequest(cartItemIds = listOf(1L, 2L, 3L)))

        assertThat(checked.cartItems).isSameAs(rows)
        assertThat(checked.productMap.keys).containsExactly(100L, 200L)
        assertThat(checked.productMap[100L]).isSameAs(product100)
        assertThat(checked.productMap[200L]).isSameAs(product200)
    }

    @Test
    fun 합계는_행마다_지금_가격에_수량을_곱해_더하고_소수_자릿수를_바꾸지_않는다() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(threeRows())
        whenever(productQueryPort.findProductsByIds(listOf(200L, 100L)))
            .thenReturn(listOf(product(id = 100L, price = "250.5"), product(id = 200L, price = "1000.50")))

        val checked = orderCreationCheck.check(BUYER_ID, OrderCreateRequest(cartItemIds = listOf(1L, 2L, 3L)))

        assertThat(checked.totalAmount).isEqualTo(BigDecimal("3753.00"))
    }

    @Test
    fun 장바구니와_상품은_장바구니_먼저_한_번씩만_조회한다() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(threeRows())
        whenever(productQueryPort.findProductsByIds(listOf(200L, 100L)))
            .thenReturn(listOf(product(id = 100L, price = "250.5"), product(id = 200L, price = "1000.50")))

        orderCreationCheck.check(BUYER_ID, OrderCreateRequest(cartItemIds = listOf(1L, 2L, 3L)))

        val order = inOrder(cartItemRepository, productQueryPort)
        order.verify(cartItemRepository).findAllById(listOf(1L, 2L, 3L))
        order.verify(productQueryPort).findProductsByIds(listOf(200L, 100L))
        verify(cartItemRepository, times(1)).findAllById(any<List<Long>>())
        verify(productQueryPort, times(1)).findProductsByIds(any())
        verifyNoMoreInteractions(cartItemRepository, productQueryPort)
    }

    @Test
    fun 같은_장바구니_ID가_겹쳐_와도_한_행으로_센다() {
        val rows = listOf(cartItem(id = 1L, productId = 100L, quantity = 2))
        whenever(cartItemRepository.findAllById(listOf(1L, 1L))).thenReturn(rows)
        whenever(productQueryPort.findProductsByIds(listOf(100L))).thenReturn(listOf(product(id = 100L, price = "1000")))

        val checked = orderCreationCheck.check(BUYER_ID, OrderCreateRequest(cartItemIds = listOf(1L, 1L)))

        assertThat(checked.cartItems).isSameAs(rows)
        assertThat(checked.totalAmount).isEqualTo(BigDecimal("2000"))
    }

    @Test
    fun 장바구니_행이_없으면_400_ORD004로_거절하고_상품을_조회하지_않는다() {
        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(emptyList())

        assertRejected(OrderCreateRequest(cartItemIds = listOf(1L)), "OrderEmptyItemsException", "ORD004", HttpStatus.BAD_REQUEST)

        verifyNoInteractions(productQueryPort)
    }

    @Test
    fun 요청한_장바구니_행_중_없는_것이_있으면_400_ORD004로_거절하고_상품을_조회하지_않는다() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L))).thenReturn(listOf(cartItem(id = 1L, productId = 100L)))

        assertRejected(OrderCreateRequest(cartItemIds = listOf(1L, 2L)), "OrderEmptyItemsException", "ORD004", HttpStatus.BAD_REQUEST)

        verifyNoInteractions(productQueryPort)
    }

    @Test
    fun 없는_장바구니_행과_남의_행이_함께_있으면_400_ORD004로_먼저_거절한다() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L)))
            .thenReturn(listOf(cartItem(id = 1L, productId = 100L, buyerId = OTHER_BUYER_ID)))

        assertRejected(OrderCreateRequest(cartItemIds = listOf(1L, 2L)), "OrderEmptyItemsException", "ORD004", HttpStatus.BAD_REQUEST)

        verifyNoInteractions(productQueryPort)
    }

    @Test
    fun 남의_장바구니_행이_섞여_있으면_403_ORD002로_거절하고_상품을_조회하지_않는다() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L))).thenReturn(
            listOf(cartItem(id = 1L, productId = 100L), cartItem(id = 2L, productId = 200L, buyerId = OTHER_BUYER_ID))
        )

        assertRejected(OrderCreateRequest(cartItemIds = listOf(1L, 2L)), "OrderAccessDeniedException", "ORD002", HttpStatus.FORBIDDEN)

        verifyNoInteractions(productQueryPort)
    }

    @Test
    fun 상품_조회를_쓸_수_없으면_503_ORD010으로_거절한다() {
        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(listOf(cartItem(id = 1L, productId = 100L)))
        whenever(productQueryPort.findProductsByIds(listOf(100L)))
            .thenThrow(ProductQueryUnavailableException("상품 목록 조회 실패", IllegalStateException("연결 실패")))

        assertRejected(
            OrderCreateRequest(cartItemIds = listOf(1L)), "OrderProductUnavailableException", "ORD010", HttpStatus.SERVICE_UNAVAILABLE
        )
    }

    @Test
    fun 조회_결과에_없는_상품이_있으면_자기_상품이_함께_있어도_404_ORD005로_거절한다() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L))).thenReturn(
            listOf(cartItem(id = 1L, productId = 100L), cartItem(id = 2L, productId = 200L))
        )
        whenever(productQueryPort.findProductsByIds(listOf(100L, 200L)))
            .thenReturn(listOf(product(id = 100L, price = "1000", sellerId = BUYER_ID)))

        assertRejected(OrderCreateRequest(cartItemIds = listOf(1L, 2L)), "OrderProductNotFoundException", "ORD005", HttpStatus.NOT_FOUND)
    }

    @Test
    fun 자기_상품이_있으면_가격이_달라도_403_ORD015로_거절한다() {
        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(listOf(cartItem(id = 1L, productId = 100L)))
        whenever(productQueryPort.findProductsByIds(listOf(100L)))
            .thenReturn(listOf(product(id = 100L, price = "1000", sellerId = BUYER_ID)))

        assertRejected(
            OrderCreateRequest(cartItemIds = listOf(1L), expectedPrices = listOf(OrderExpectedPriceRequest(1L, BigDecimal("900")))),
            "OrderSelfPurchaseException", "ORD015", HttpStatus.FORBIDDEN
        )
    }

    @Test
    fun 화면에_보인_가격과_지금_가격이_다른_행만_담아_409_ORD014로_거절한다() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(
            listOf(
                cartItem(id = 1L, productId = 100L),
                cartItem(id = 2L, productId = 200L),
                cartItem(id = 3L, productId = 300L)
            )
        )
        whenever(productQueryPort.findProductsByIds(listOf(100L, 200L, 300L))).thenReturn(
            listOf(product(id = 100L, price = "1000"), product(id = 200L, price = "2000"), product(id = 300L, price = "3000"))
        )
        val request = OrderCreateRequest(
            cartItemIds = listOf(1L, 2L, 3L),
            expectedPrices = listOf(
                OrderExpectedPriceRequest(1L, BigDecimal("900")),
                OrderExpectedPriceRequest(2L, BigDecimal("2000.00"))
            )
        )

        assertThatThrownBy { orderCreationCheck.check(BUYER_ID, request) }
            .isInstanceOfSatisfying(OrderPriceChangedException::class.java) {
                assertThat(it.errorCode.code).isEqualTo("ORD014")
                assertThat(it.errorCode.status).isEqualTo(HttpStatus.CONFLICT)
                assertThat(it.changes).containsExactly(
                    OrderPriceChange(
                        cartItemId = 1L,
                        productId = 100L,
                        expectedPrice = BigDecimal("900"),
                        currentPrice = BigDecimal("1000")
                    )
                )
            }
    }

    @Test
    fun 가격이_다르면_합계가_한도를_넘어도_409_ORD014로_거절한다() {
        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(listOf(cartItem(id = 1L, productId = 100L, quantity = 2)))
        whenever(productQueryPort.findProductsByIds(listOf(100L))).thenReturn(listOf(product(id = 100L, price = "99999999.99")))

        assertRejected(
            OrderCreateRequest(cartItemIds = listOf(1L), expectedPrices = listOf(OrderExpectedPriceRequest(1L, BigDecimal("1000")))),
            "OrderPriceChangedException", "ORD014", HttpStatus.CONFLICT
        )
    }

    @Test
    fun 합계가_한도를_넘으면_400_ORD011로_거절한다() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L))).thenReturn(
            listOf(cartItem(id = 1L, productId = 100L), cartItem(id = 2L, productId = 200L))
        )
        whenever(productQueryPort.findProductsByIds(listOf(100L, 200L)))
            .thenReturn(listOf(product(id = 100L, price = "99999999.99"), product(id = 200L, price = "0.01")))

        assertRejected(
            OrderCreateRequest(cartItemIds = listOf(1L, 2L)), "OrderTotalAmountExceededException", "ORD011", HttpStatus.BAD_REQUEST
        )
    }

    @Test
    fun 합계가_한도와_같으면_통과한다() {
        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(listOf(cartItem(id = 1L, productId = 100L)))
        whenever(productQueryPort.findProductsByIds(listOf(100L))).thenReturn(listOf(product(id = 100L, price = "99999999.99")))

        val checked = orderCreationCheck.check(BUYER_ID, OrderCreateRequest(cartItemIds = listOf(1L)))

        assertThat(checked.totalAmount).isEqualTo(BigDecimal("99999999.99"))
    }

    private fun assertRejected(request: OrderCreateRequest, exceptionName: String, code: String, status: HttpStatus) {
        assertThatThrownBy { orderCreationCheck.check(BUYER_ID, request) }
            .isInstanceOfSatisfying(BusinessException::class.java) {
                assertThat(it.javaClass.simpleName).isEqualTo(exceptionName)
                assertThat(it.errorCode.code).isEqualTo(code)
                assertThat(it.errorCode.status).isEqualTo(status)
            }
    }

    private fun threeRows(): List<CartItem> =
        listOf(
            cartItem(id = 1L, productId = 200L, quantity = 2),
            cartItem(id = 2L, productId = 100L, quantity = 3),
            cartItem(id = 3L, productId = 200L, quantity = 1)
        )

    private fun cartItem(id: Long, productId: Long, quantity: Int = 1, buyerId: Long = BUYER_ID): CartItem {
        val cartItem = CartItem.create(
            buyerId = buyerId,
            productId = productId,
            productName = "상품",
            productPrice = BigDecimal("1000"),
            productImageUrl = null,
            quantity = quantity
        )
        ReflectionTestUtils.setField(cartItem, "id", id)
        return cartItem
    }

    private fun product(id: Long, price: String, sellerId: Long = SELLER_ID) =
        ProductInfo(id = id, name = "상품", price = BigDecimal(price), sellerId = sellerId)

    companion object {
        private const val BUYER_ID = 10L
        private const val OTHER_BUYER_ID = 11L
        private const val SELLER_ID = 20L
    }
}
