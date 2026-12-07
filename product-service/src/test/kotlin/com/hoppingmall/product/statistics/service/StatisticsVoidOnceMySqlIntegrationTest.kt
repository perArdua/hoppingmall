package com.hoppingmall.product.statistics.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.product.category.dto.request.CategoryCreateRequest
import com.hoppingmall.product.category.service.CategoryCommandService
import com.hoppingmall.product.common.enums.ProductStatus
import com.hoppingmall.product.product.domain.ProductStatistics
import com.hoppingmall.product.product.domain.repository.ProductStatisticsRepository
import com.hoppingmall.product.product.domain.repository.StatisticsEventLogRepository
import com.hoppingmall.product.product.dto.request.ProductCreateRequest
import com.hoppingmall.product.product.service.ProductCommandService
import com.hoppingmall.product.product.service.ProductStatisticsCommandService
import com.hoppingmall.product.statistics.port.OrderItemInfo
import com.hoppingmall.product.statistics.port.OrderItemQueryPort
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import com.hoppingmall.product.support.UploadedImageSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@DisplayName("결제 취소와 역보상이 같은 주문에 모두 올 때의 상품 통계 MySQL 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class StatisticsVoidOnceMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var statisticsEventLogRepository: StatisticsEventLogRepository

    @Autowired
    private lateinit var productStatisticsCommandService: ProductStatisticsCommandService

    @Autowired
    private lateinit var productStatisticsRepository: ProductStatisticsRepository

    @Autowired
    private lateinit var productCommandService: ProductCommandService

    @Autowired
    private lateinit var categoryCommandService: CategoryCommandService

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @Autowired
    private lateinit var kafkaEventMapper: KafkaEventMapper

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    private val orderItemQueryPort: OrderItemQueryPort = mock()

    private lateinit var consumer: StatisticsEventConsumer

    private var productId: Long = 0

    @BeforeEach
    fun setUp() {
        STATISTICS_TABLES.forEach { jdbcTemplate.update("DELETE FROM $it") }
        consumer = StatisticsEventConsumer(
            statisticsEventLogRepository, orderItemQueryPort, productStatisticsCommandService,
            objectMapper, kafkaEventMapper, transactionTemplate
        )
        val categoryId = categoryCommandService.createCategory(CategoryCreateRequest(name = "통계-무효화", parentCategoryId = null)).id
        productId = createProduct(categoryId)
        whenever(orderItemQueryPort.findByOrderId(ORDER_ID)).thenReturn(
            listOf(OrderItemInfo(id = 1L, orderId = ORDER_ID, productId = productId, quantity = 3, totalPrice = BigDecimal("3000")))
        )
        whenever(orderItemQueryPort.findByOrderId(OTHER_ORDER_ID)).thenReturn(
            listOf(OrderItemInfo(id = 2L, orderId = OTHER_ORDER_ID, productId = productId, quantity = 2, totalPrice = BigDecimal("2000")))
        )
        consumer.handlePaymentCompleted(completedMessage(OTHER_ORDER_ID, OTHER_PAYMENT_ID, OTHER_TRANSACTION_ID))
        consumer.handlePaymentCompleted(completedMessage(ORDER_ID, PAYMENT_ID, TRANSACTION_ID))
    }

    @AfterEach
    fun tearDown() {
        STATISTICS_TABLES.forEach { jdbcTemplate.update("DELETE FROM $it") }
    }

    @Test
    fun 역보상_뒤에_같은_결제의_결제_취소가_와도_판매는_한_번만_빠진다() {
        consumer.handlePaymentReversal(reversalMessage())
        consumer.handleCompensationEvent(cancelledMessage())

        assertOnlyOtherOrderRemains()
        assertThat(logCount()).isEqualTo(4)
    }

    @Test
    fun 결제_취소_뒤에_같은_주문의_역보상이_와도_판매는_한_번만_빠진다() {
        consumer.handleCompensationEvent(cancelledMessage())
        consumer.handlePaymentReversal(reversalMessage())

        assertOnlyOtherOrderRemains()
        assertThat(logCount()).isEqualTo(4)
    }

    @Test
    fun 역보상과_결제_취소가_동시에_와도_판매는_한_번만_빠진다() {
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val futures = listOf(
                executor.submit { start.await(); retryOnce { consumer.handlePaymentReversal(reversalMessage()) } },
                executor.submit { start.await(); retryOnce { consumer.handleCompensationEvent(cancelledMessage()) } }
            )
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        assertOnlyOtherOrderRemains()
        assertThat(logCount()).isEqualTo(4)
    }

    private fun retryOnce(action: () -> Unit) {
        runCatching(action).onFailure { action() }
    }

    private fun assertOnlyOtherOrderRemains() {
        val stats = stats()
        assertThat(stats.totalSalesQuantity).isEqualTo(2L)
        assertThat(stats.totalSalesAmount).isEqualByComparingTo("2000")
        assertThat(stats.orderCount).isEqualTo(1L)
    }

    private fun stats(): ProductStatistics = productStatisticsRepository.findByProductId(productId)!!

    private fun logCount(): Int =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM statistics_event_logs", Int::class.java)!!

    private fun completedMessage(orderId: Long, paymentId: Long, transactionId: String) =
        """{"paymentId":$paymentId,"orderId":$orderId,"userId":$BUYER_ID,"amount":3000,"pointAmount":0,"transactionId":"$transactionId","completedAt":"2026-11-13T07:57:44"}"""

    private fun cancelledMessage() =
        """{"eventType":"PaymentCancelled","eventId":"payment-cancelled-$PAYMENT_ID","paymentId":$PAYMENT_ID,"orderId":$ORDER_ID,"userId":$BUYER_ID,"amount":"3000","transactionId":"$TRANSACTION_ID"}"""

    private fun reversalMessage() =
        """{"eventId":"reversal-$TRANSACTION_ID","paymentId":$PAYMENT_ID,"orderId":$ORDER_ID,"userId":$BUYER_ID,"amount":"3000","transactionId":"","eventType":"PaymentReversalRequested"}"""

    private fun createProduct(categoryId: Long): Long =
        productCommandService.createProduct(
            ProductCreateRequest(
                sellerId = SELLER_ID,
                categoryId = categoryId,
                name = "통계 무효화 상품",
                description = "통계 무효화 상품 설명",
                price = BigDecimal("1000"),
                imageUrls = UploadedImageSupport.register(jdbcTemplate, listOf("a.jpg")),
                status = ProductStatus.AVAILABLE
            )
        ).id

    companion object {
        private const val SELLER_ID = 9_601L
        private const val BUYER_ID = 9_602L
        private const val ORDER_ID = 9_603L
        private const val PAYMENT_ID = 9_604L
        private const val TRANSACTION_ID = "txn-9604"
        private const val OTHER_ORDER_ID = 9_605L
        private const val OTHER_PAYMENT_ID = 9_606L
        private const val OTHER_TRANSACTION_ID = "txn-9606"
        private val STATISTICS_TABLES = listOf(
            "statistics_event_logs", "product_statistics", "wishlists", "reviews", "product_images", "products", "categories"
        )
    }
}
