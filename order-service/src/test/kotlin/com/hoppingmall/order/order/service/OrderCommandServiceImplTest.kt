package com.hoppingmall.order.order.service

import com.hoppingmall.idempotency.IdempotencyRequestContext
import com.hoppingmall.idempotency.IdempotencyTxRecorder
import com.hoppingmall.idempotency.PendingIdempotency
import com.hoppingmall.order.cartItem.domain.CartItem
import com.hoppingmall.order.cartItem.domain.repository.CartItemRepository
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.dto.request.OrderCreateRequest
import com.hoppingmall.order.order.enum.OrderStatus
import com.hoppingmall.order.order.exception.OrderAccessDeniedException
import com.hoppingmall.order.order.exception.OrderCartChangedException
import com.hoppingmall.order.order.exception.OrderEmptyItemsException
import com.hoppingmall.order.order.exception.OrderNotFoundException
import com.hoppingmall.order.order.exception.OrderBusyException
import com.hoppingmall.order.order.exception.OrderOutOfStockException
import com.hoppingmall.order.order.exception.OrderReservationFencedException
import com.hoppingmall.order.config.OrderMetrics
import com.hoppingmall.order.port.InventoryCommandPort
import com.hoppingmall.order.port.PaymentCancellationResult
import com.hoppingmall.order.port.PaymentCommandPort
import com.hoppingmall.order.port.ProductInfo
import com.hoppingmall.order.port.ProductQueryPort
import com.hoppingmall.outbox.service.TransactionalEventPublisher
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.web.client.HttpClientErrorException
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.Optional

@DisplayName("OrderCommandServiceImpl")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@ExtendWith(MockitoExtension::class)
class OrderCommandServiceImplTest {

    @Mock
    private lateinit var orderRepository: OrderRepository

    @Mock
    private lateinit var orderItemRepository: OrderItemRepository

    @Mock
    private lateinit var cartItemRepository: CartItemRepository

    @Mock
    private lateinit var productQueryPort: ProductQueryPort

    @Mock
    private lateinit var inventoryCommandPort: InventoryCommandPort

    @Mock
    private lateinit var paymentCommandPort: PaymentCommandPort

    @Mock
    private lateinit var transactionalEventPublisher: TransactionalEventPublisher

    @Mock
    private lateinit var orderMetrics: OrderMetrics

    @Mock
    private lateinit var transactionTemplate: TransactionTemplate

    @Mock
    private lateinit var refundRepository: RefundRepository

    @Mock
    private lateinit var fence: ReservationFence

    @Mock
    private lateinit var idempotencyTxRecorder: IdempotencyTxRecorder

    private lateinit var service: OrderCommandServiceImpl

    @BeforeEach
    fun setUp() {
        Mockito.lenient().`when`(transactionTemplate.execute(any<TransactionCallback<Any>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val callback = invocation.arguments[0] as TransactionCallback<Any?>
            callback.doInTransaction(mock())
        }
        service = OrderCommandServiceImpl(
            orderRepository, orderItemRepository, cartItemRepository,
            productQueryPort, inventoryCommandPort, paymentCommandPort,
            transactionalEventPublisher, orderMetrics, transactionTemplate, refundRepository
        )
        Mockito.lenient().`when`(fence.enabled).thenReturn(true)
        service.reservationFence = fence
        service.idempotencyTxRecorder = idempotencyTxRecorder
    }

    @AfterEach
    fun clearRequestContext() {
        IdempotencyRequestContext.clear()
    }

    @Test
    fun 주문_생성_시_재고_예약을_수행한다() {
        val cartItem = createCartItem(id = 1L, buyerId = 10L, productId = 100L, quantity = 2)
        val productInfo = createProductInfo(id = 100L, sellerId = 5L)

        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(listOf(cartItem))
        whenever(productQueryPort.findProductsByIds(listOf(100L))).thenReturn(listOf(productInfo))
        whenever(inventoryCommandPort.batchReserveStock(listOf(100L to 2))).thenReturn(mapOf(100L to "rsv-1"))
        whenever(cartItemRepository.deleteUnchanged(1L, 10L, 2)).thenReturn(1)
        whenever(orderRepository.save(any<Order>())).thenAnswer {
            val order = it.arguments[0] as Order
            setEntityId(order, 1L)
            order
        }
        whenever(orderItemRepository.saveAll(any<List<OrderItem>>())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val items = it.arguments[0] as List<OrderItem>
            items.forEachIndexed { idx, item -> setEntityId(item, (idx + 1).toLong()) }
            items
        }

        val result = service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L)))

        verify(inventoryCommandPort).batchReserveStock(listOf(100L to 2))
        assertThat(result).isNotNull
        assertThat(result.status).isEqualTo(OrderStatus.PAYING)
    }

    @Test
    fun 같은_상품_장바구니_행이_여러_개면_수량을_합쳐_상품당_한_번만_예약한다() {
        val cartItem1 = createCartItem(id = 1L, buyerId = 10L, productId = 100L, quantity = 2)
        val cartItem2 = createCartItem(id = 2L, buyerId = 10L, productId = 100L, quantity = 3)
        val cartItem3 = createCartItem(id = 3L, buyerId = 10L, productId = 200L, quantity = 1)

        whenever(cartItemRepository.findAllById(listOf(1L, 2L, 3L))).thenReturn(listOf(cartItem1, cartItem2, cartItem3))
        whenever(productQueryPort.findProductsByIds(listOf(100L, 200L)))
            .thenReturn(listOf(createProductInfo(id = 100L, sellerId = 5L), createProductInfo(id = 200L, sellerId = 6L)))
        whenever(inventoryCommandPort.batchReserveStock(listOf(100L to 5, 200L to 1)))
            .thenReturn(mapOf(100L to "rsv-100", 200L to "rsv-200"))
        stubCartClaim()
        whenever(orderRepository.save(any<Order>())).thenAnswer {
            val order = it.arguments[0] as Order
            setEntityId(order, 1L)
            order
        }
        val savedItems = mutableListOf<OrderItem>()
        whenever(orderItemRepository.saveAll(any<List<OrderItem>>())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val items = it.arguments[0] as List<OrderItem>
            items.forEachIndexed { idx, item -> setEntityId(item, (idx + 1).toLong()) }
            savedItems.addAll(items)
            items
        }

        val result = service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L, 2L, 3L)))

        verify(inventoryCommandPort).batchReserveStock(listOf(100L to 5, 200L to 1))
        assertThat(result.items.map { it.quantity }).containsExactly(2, 3, 1)
        assertThat(savedItems.map { it.reservationId }).containsExactly("rsv-100", "rsv-100", "rsv-200")
    }

    @Test
    fun 재고_예약_실패_시_이전_예약을_롤백한다() {
        val cartItem1 = createCartItem(id = 1L, buyerId = 10L, productId = 100L, quantity = 1)
        val cartItem2 = createCartItem(id = 2L, buyerId = 10L, productId = 200L, quantity = 1)
        val productInfo1 = createProductInfo(id = 100L, sellerId = 5L)
        val productInfo2 = createProductInfo(id = 200L, sellerId = 6L)

        whenever(cartItemRepository.findAllById(listOf(1L, 2L))).thenReturn(listOf(cartItem1, cartItem2))
        whenever(productQueryPort.findProductsByIds(any())).thenReturn(listOf(productInfo1, productInfo2))
        whenever(inventoryCommandPort.batchReserveStock(any())).thenThrow(RuntimeException("재고 부족"))

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L, 2L))) }
            .isInstanceOf(RuntimeException::class.java)
    }

    @Test
    fun 재고_서비스가_재고_부족으로_400을_응답하면_409_ORD007_재고_부족_예외로_바꾼다() {
        stubReservableCart()
        whenever(inventoryCommandPort.batchReserveStock(any()))
            .thenThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "INV002", HttpHeaders.EMPTY, """{"code":"INV002"}""".toByteArray(), null))

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L))) }
            .isInstanceOf(OrderOutOfStockException::class.java)
            .extracting { (it as OrderOutOfStockException).errorCode }
            .satisfies({ errorCode ->
                assertThat(errorCode.code).isEqualTo("ORD007")
                assertThat(errorCode.status).isEqualTo(HttpStatus.CONFLICT)
            })
        verify(orderRepository, never()).save(any<Order>())
        verify(cartItemRepository, never()).deleteUnchanged(any(), any(), any())
    }

    @Test
    fun 재고_서비스가_429를_응답하면_ORD008_혼잡_예외로_바꾼다() {
        stubReservableCart()
        whenever(inventoryCommandPort.batchReserveStock(any()))
            .thenThrow(HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "INV005", HttpHeaders.EMPTY, ByteArray(0), null))

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L))) }
            .isInstanceOf(OrderBusyException::class.java)
            .extracting { (it as OrderBusyException).errorCode }
            .satisfies({ errorCode ->
                assertThat(errorCode.code).isEqualTo("ORD008")
                assertThat(errorCode.status).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
            })
        verify(orderRepository, never()).save(any<Order>())
        verify(cartItemRepository, never()).deleteUnchanged(any(), any(), any())
    }

    @Test
    fun 재고_서비스의_409는_그대로_전파한다() {
        stubReservableCart()
        val conflict = HttpClientErrorException.create(HttpStatus.CONFLICT, "INV004", HttpHeaders.EMPTY, ByteArray(0), null)
        whenever(inventoryCommandPort.batchReserveStock(any())).thenThrow(conflict)

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L))) }
            .isSameAs(conflict)
        verify(orderRepository, never()).save(any<Order>())
    }

    @Test
    fun fence_충돌이면_ORD009로_끝나고_주문을_저장하지_않으며_예약을_중복_없이_한_번_배치_취소한다() {
        openClaimByCommitRequest()
        whenever(cartItemRepository.findAllById(listOf(1L, 2L))).thenReturn(
            listOf(
                createCartItem(id = 1L, buyerId = 10L, productId = 100L, quantity = 1),
                createCartItem(id = 2L, buyerId = 10L, productId = 200L, quantity = 2)
            )
        )
        whenever(productQueryPort.findProductsByIds(listOf(100L, 200L)))
            .thenReturn(listOf(createProductInfo(id = 100L, sellerId = 5L), createProductInfo(id = 200L, sellerId = 5L)))
        whenever(inventoryCommandPort.batchReserveStock(listOf(100L to 1, 200L to 2)))
            .thenReturn(mapOf(100L to "rsv-1", 200L to "rsv-1"))
        whenever(fence.link(any())).thenReturn(listOf("rsv-1"))
        whenever(fence.abortForCancel(listOf("rsv-1"))).thenReturn(listOf("rsv-1"))

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L, 2L))) }
            .isInstanceOf(OrderReservationFencedException::class.java)
            .extracting { (it as OrderReservationFencedException).errorCode }
            .satisfies({ errorCode ->
                assertThat(errorCode.code).isEqualTo("ORD009")
                assertThat(errorCode.status).isEqualTo(HttpStatus.CONFLICT)
            })
        verify(orderRepository, never()).save(any<Order>())
        verify(cartItemRepository, never()).deleteUnchanged(any(), any(), any())
        verify(inventoryCommandPort, times(1)).cancelReservations(listOf("rsv-1"))
    }

    @Test
    fun fence_충돌_뒤_예약_취소가_실패해도_ORD009가_그대로_나간다() {
        openClaimByCommitRequest()
        stubCartOfTwoRowsForOneProduct()
        whenever(fence.link(any())).thenReturn(listOf("rsv-1"))
        whenever(fence.abortForCancel(listOf("rsv-1"))).thenReturn(listOf("rsv-1"))
        whenever(inventoryCommandPort.cancelReservations(any())).thenThrow(RuntimeException("재고 서비스 연결 실패"))

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L, 2L))) }
            .isInstanceOf(OrderReservationFencedException::class.java)
        verify(inventoryCommandPort, times(1)).cancelReservations(listOf("rsv-1"))
        verify(orderRepository, never()).save(any<Order>())
    }

    @Test
    fun fence가_켜져_있고_충돌이_없으면_주문_저장_전에_예약을_연결한다() {
        stubCartOfTwoRowsForOneProduct()
        stubOrderSave()
        stubCartClaim()
        whenever(fence.link(any())).thenReturn(emptyList())

        val result = service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L, 2L)))

        assertThat(result.status).isEqualTo(OrderStatus.PAYING)
        val order = inOrder(fence, orderRepository)
        order.verify(fence).link(argThat<Collection<String>> { toList() == listOf("rsv-1") })
        order.verify(orderRepository).save(any<Order>())
        verify(inventoryCommandPort, never()).cancelReservations(any())
    }

    @Test
    fun fence_플래그가_꺼져_있으면_fence를_부르지_않고_주문을_생성한다() {
        stubCartOfTwoRowsForOneProduct()
        stubOrderSave()
        stubCartClaim()
        whenever(fence.enabled).thenReturn(false)

        val result = service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L, 2L)))

        assertThat(result.status).isEqualTo(OrderStatus.PAYING)
        verify(fence, never()).link(any())
        verify(inventoryCommandPort, never()).cancelReservations(any())
    }

    @Test
    fun 읽은_장바구니_행_하나라도_수량이_바뀌었거나_없어서_지우지_못하면_409_ORD017로_끝나고_받은_예약을_한_번_취소한다() {
        openClaimByCommitRequest()
        stubCartOfTwoRowsForOneProduct()
        stubOrderSave()
        whenever(cartItemRepository.deleteUnchanged(1L, 10L, 1)).thenReturn(1)
        whenever(cartItemRepository.deleteUnchanged(2L, 10L, 2)).thenReturn(0)
        whenever(fence.abortForCancel(listOf("rsv-1"))).thenReturn(listOf("rsv-1"))

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L, 2L))) }
            .isInstanceOf(OrderCartChangedException::class.java)
            .extracting { (it as OrderCartChangedException).errorCode }
            .satisfies({ errorCode ->
                assertThat(errorCode.code).isEqualTo("ORD017")
                assertThat(errorCode.status).isEqualTo(HttpStatus.CONFLICT)
            })
        verify(inventoryCommandPort, times(1)).cancelReservations(listOf("rsv-1"))
        verify(orderMetrics, never()).recordOrderCreated(any())
    }

    @Test
    fun 장바구니_행은_id_순서로_읽은_구매자와_수량이_그대로일_때만_지운다() {
        whenever(cartItemRepository.findAllById(listOf(2L, 1L))).thenReturn(
            listOf(
                createCartItem(id = 2L, buyerId = 10L, productId = 100L, quantity = 2),
                createCartItem(id = 1L, buyerId = 10L, productId = 100L, quantity = 1)
            )
        )
        whenever(productQueryPort.findProductsByIds(listOf(100L))).thenReturn(listOf(createProductInfo(id = 100L, sellerId = 5L)))
        whenever(inventoryCommandPort.batchReserveStock(listOf(100L to 3))).thenReturn(mapOf(100L to "rsv-1"))
        stubOrderSave()
        stubCartClaim()

        service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(2L, 1L)))

        val claims = inOrder(cartItemRepository)
        claims.verify(cartItemRepository).deleteUnchanged(1L, 10L, 1)
        claims.verify(cartItemRepository).deleteUnchanged(2L, 10L, 2)
        verify(inventoryCommandPort, never()).cancelReservations(any())
    }

    private fun stubCartClaim() {
        whenever(cartItemRepository.deleteUnchanged(any(), any(), any())).thenReturn(1)
    }

    private fun openClaimByCommitRequest() {
        IdempotencyRequestContext.open(
            PendingIdempotency("scoped-key", "POST", "/api/v1/orders", "fingerprint", 24)
        )
    }

    private fun stubCartOfTwoRowsForOneProduct() {
        whenever(cartItemRepository.findAllById(listOf(1L, 2L))).thenReturn(
            listOf(
                createCartItem(id = 1L, buyerId = 10L, productId = 100L, quantity = 1),
                createCartItem(id = 2L, buyerId = 10L, productId = 100L, quantity = 2)
            )
        )
        whenever(productQueryPort.findProductsByIds(listOf(100L))).thenReturn(listOf(createProductInfo(id = 100L, sellerId = 5L)))
        whenever(inventoryCommandPort.batchReserveStock(listOf(100L to 3))).thenReturn(mapOf(100L to "rsv-1"))
    }

    private fun stubOrderSave() {
        whenever(orderRepository.save(any<Order>())).thenAnswer {
            val order = it.arguments[0] as Order
            setEntityId(order, 1L)
            order
        }
        whenever(orderItemRepository.saveAll(any<List<OrderItem>>())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val items = it.arguments[0] as List<OrderItem>
            items.forEachIndexed { idx, item -> setEntityId(item, (idx + 1).toLong()) }
            items
        }
    }

    @Test
    fun 재고_서비스의_400이_아닌_클라이언트_오류는_그대로_전파한다() {
        stubReservableCart()
        val notFound = HttpClientErrorException.create(HttpStatus.NOT_FOUND, "INV001", HttpHeaders.EMPTY, ByteArray(0), null)
        whenever(inventoryCommandPort.batchReserveStock(any())).thenThrow(notFound)

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L))) }
            .isSameAs(notFound)
        verify(orderRepository, never()).save(any<Order>())
    }

    private fun stubReservableCart() {
        whenever(cartItemRepository.findAllById(listOf(1L)))
            .thenReturn(listOf(createCartItem(id = 1L, buyerId = 10L, productId = 100L, quantity = 1)))
        whenever(productQueryPort.findProductsByIds(listOf(100L))).thenReturn(listOf(createProductInfo(id = 100L, sellerId = 5L)))
    }

    @Test
    fun 빈_장바구니로_주문_생성_시_예외가_발생한다() {
        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(emptyList())

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L))) }
            .isInstanceOf(OrderEmptyItemsException::class.java)
    }

    @Test
    fun 다른_사용자의_장바구니로_주문_시_예외가_발생한다() {
        val cartItem = createCartItem(id = 1L, buyerId = 99L, productId = 100L, quantity = 1)
        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(listOf(cartItem))

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L))) }
            .isInstanceOf(OrderAccessDeniedException::class.java)
    }

    @Test
    fun 주문_취소_시_reservationId가_있으면_예약_취소를_수행한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)

        val orderItem = OrderItem.create(
            orderId = 1L, sellerId = 5L, productId = 100L,
            productName = "상품A", productPrice = BigDecimal("50000"),
            quantity = 1, reservationId = "rsv-1"
        )
        setEntityId(orderItem, 10L)

        whenever(orderRepository.findById(1L)).thenReturn(Optional.of(order))
        whenever(orderItemRepository.findByOrderId(1L)).thenReturn(listOf(orderItem))

        service.cancelOrder(10L, 1L)

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verify(inventoryCommandPort).cancelReservations(listOf("rsv-1"))
        verify(inventoryCommandPort, never()).increaseStock(any(), any())
    }

    @Test
    fun PAYING_상태_주문_취소_시_결제_취소를_요청한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)
        order.updateStatus(OrderStatus.PAYING)

        val orderItem = OrderItem.create(
            orderId = 1L, sellerId = 5L, productId = 100L,
            productName = "상품A", productPrice = BigDecimal("50000"),
            quantity = 1, reservationId = "rsv-1"
        )
        setEntityId(orderItem, 10L)

        whenever(orderRepository.findById(1L)).thenReturn(Optional.of(order))
        whenever(orderItemRepository.findByOrderId(1L)).thenReturn(listOf(orderItem))
        whenever(paymentCommandPort.cancelPayment(1L)).thenReturn(PaymentCancellationResult.CANCELLED)

        service.cancelOrder(10L, 1L)

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verify(paymentCommandPort).cancelPayment(1L)
    }

    @Test
    fun 주문_취소_시_reservationId가_없으면_재고_증가를_수행한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)

        val orderItem = OrderItem.create(
            orderId = 1L, sellerId = 5L, productId = 100L,
            productName = "상품A", productPrice = BigDecimal("50000"),
            quantity = 1
        )
        setEntityId(orderItem, 10L)

        whenever(orderRepository.findById(1L)).thenReturn(Optional.of(order))
        whenever(orderItemRepository.findByOrderId(1L)).thenReturn(listOf(orderItem))

        service.cancelOrder(10L, 1L)

        assertThat(order.status).isEqualTo(OrderStatus.CANCELLED)
        verify(inventoryCommandPort).increaseStock(100L, 1)
        verify(inventoryCommandPort, never()).cancelReservations(any())
    }

    @Test
    fun 존재하지_않는_주문_취소_시_예외가_발생한다() {
        whenever(orderRepository.findById(1L)).thenReturn(Optional.empty())

        assertThatThrownBy { service.cancelOrder(10L, 1L) }
            .isInstanceOf(OrderNotFoundException::class.java)
    }

    @Test
    fun 다른_사용자의_주문_취소_시_예외가_발생한다() {
        val order = Order.create(buyerId = 99L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)
        whenever(orderRepository.findById(1L)).thenReturn(Optional.of(order))

        assertThatThrownBy { service.cancelOrder(10L, 1L) }
            .isInstanceOf(OrderAccessDeniedException::class.java)
    }

    private fun createCartItem(id: Long, buyerId: Long, productId: Long, quantity: Int): CartItem {
        val cartItem = CartItem.create(
            buyerId = buyerId,
            productId = productId,
            productName = "상품-$productId",
            productPrice = BigDecimal("25000"),
            productImageUrl = null,
            quantity = quantity
        )
        setEntityId(cartItem, id)
        return cartItem
    }

    private fun createProductInfo(id: Long, sellerId: Long): ProductInfo {
        return ProductInfo(id = id, name = "상품-$id", price = BigDecimal("25000"), sellerId = sellerId)
    }

    @Test
    fun PAID_상태_주문_취소_시_CANCEL_REQUESTED로_전환하고_이벤트를_발행한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)

        val orderItem = OrderItem.create(
            orderId = 1L, sellerId = 5L, productId = 100L,
            productName = "상품A", productPrice = BigDecimal("50000"),
            quantity = 1, reservationId = "rsv-1"
        )
        setEntityId(orderItem, 10L)

        whenever(orderRepository.findById(1L)).thenReturn(Optional.of(order))
        whenever(orderItemRepository.findByOrderId(1L)).thenReturn(listOf(orderItem))

        service.cancelOrder(10L, 1L)

        assertThat(order.status).isEqualTo(OrderStatus.CANCEL_REQUESTED)
        verify(transactionalEventPublisher).publishEvent(
            aggregateType = eq("Order"),
            aggregateId = eq("1"),
            eventType = eq("PaymentCancellationRequested"),
            eventData = any(),
            topic = any(),
            partitionKey = eq("1")
        )
    }

    @Test
    fun 취소_불가능한_상태의_주문_취소_시_예외가_발생한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)
        order.updateStatus(OrderStatus.SHIPPED)
        order.updateStatus(OrderStatus.DELIVERED)

        whenever(orderRepository.findById(1L)).thenReturn(Optional.of(order))

        assertThatThrownBy { service.cancelOrder(10L, 1L) }
            .isInstanceOf(com.hoppingmall.order.order.exception.OrderInvalidStatusException::class.java)
    }

    @Test
    fun 존재하지_않는_상품으로_주문_시_예외가_발생한다() {
        val cartItem = createCartItem(id = 1L, buyerId = 10L, productId = 100L, quantity = 1)

        whenever(cartItemRepository.findAllById(listOf(1L))).thenReturn(listOf(cartItem))
        whenever(productQueryPort.findProductsByIds(listOf(100L))).thenReturn(emptyList())

        assertThatThrownBy { service.createOrder(10L, OrderCreateRequest(cartItemIds = listOf(1L))) }
            .isInstanceOf(com.hoppingmall.order.order.exception.OrderProductNotFoundException::class.java)
    }

    @Test
    fun PAYING_상태_주문_취소_시_트랜잭션_내부_조회_실패하면_예외가_발생한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)
        order.updateStatus(OrderStatus.PAYING)

        val orderItem = OrderItem.create(
            orderId = 1L, sellerId = 5L, productId = 100L,
            productName = "상품A", productPrice = BigDecimal("50000"),
            quantity = 1, reservationId = "rsv-1"
        )
        setEntityId(orderItem, 10L)

        Mockito.`when`(orderRepository.findById(1L))
            .thenReturn(Optional.of(order))
            .thenReturn(Optional.empty())
        whenever(orderItemRepository.findByOrderId(1L)).thenReturn(listOf(orderItem))

        assertThatThrownBy { service.cancelOrder(10L, 1L) }
            .isInstanceOf(OrderNotFoundException::class.java)
    }

    @Test
    fun CREATED_상태_주문_취소_시_트랜잭션_내부_조회_실패하면_예외가_발생한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)

        val orderItem = OrderItem.create(
            orderId = 1L, sellerId = 5L, productId = 100L,
            productName = "상품A", productPrice = BigDecimal("50000"),
            quantity = 1, reservationId = "rsv-1"
        )
        setEntityId(orderItem, 10L)

        Mockito.`when`(orderRepository.findById(1L))
            .thenReturn(Optional.of(order))
            .thenReturn(Optional.empty())
        whenever(orderItemRepository.findByOrderId(1L)).thenReturn(listOf(orderItem))

        assertThatThrownBy { service.cancelOrder(10L, 1L) }
            .isInstanceOf(OrderNotFoundException::class.java)
    }

    @Test
    fun PAID_상태_주문_취소_시_트랜잭션_내부_조회_실패하면_예외가_발생한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)
        order.updateStatus(OrderStatus.PAYING)
        order.updateStatus(OrderStatus.PAID)

        val orderItem = OrderItem.create(
            orderId = 1L, sellerId = 5L, productId = 100L,
            productName = "상품A", productPrice = BigDecimal("50000"),
            quantity = 1, reservationId = "rsv-1"
        )
        setEntityId(orderItem, 10L)

        Mockito.`when`(orderRepository.findById(1L))
            .thenReturn(Optional.of(order))
            .thenReturn(Optional.empty())
        whenever(orderItemRepository.findByOrderId(1L)).thenReturn(listOf(orderItem))

        assertThatThrownBy { service.cancelOrder(10L, 1L) }
            .isInstanceOf(OrderNotFoundException::class.java)
    }

    @Test
    fun CREATED_상태_주문_취소_후_최종_조회_시_주문이_없으면_예외가_발생한다() {
        val order = Order.create(buyerId = 10L, totalAmount = BigDecimal("50000"))
        setEntityId(order, 1L)

        val orderItem = OrderItem.create(
            orderId = 1L, sellerId = 5L, productId = 100L,
            productName = "상품A", productPrice = BigDecimal("50000"),
            quantity = 1, reservationId = "rsv-1"
        )
        setEntityId(orderItem, 10L)

        Mockito.`when`(orderRepository.findById(1L))
            .thenReturn(Optional.of(order))
            .thenReturn(Optional.of(order))
            .thenReturn(Optional.empty())
        whenever(orderItemRepository.findByOrderId(1L)).thenReturn(listOf(orderItem))

        assertThatThrownBy { service.cancelOrder(10L, 1L) }
            .isInstanceOf(OrderNotFoundException::class.java)
    }

    private fun setEntityId(entity: Any, id: Long) {
        ReflectionTestUtils.setField(entity, "id", id)
    }
}
