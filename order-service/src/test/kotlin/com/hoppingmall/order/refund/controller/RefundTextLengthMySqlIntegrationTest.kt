package com.hoppingmall.order.refund.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.order.order.domain.Order
import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.order.service.StockConfirmationWindow
import com.hoppingmall.order.port.PaymentInfo
import com.hoppingmall.order.port.PaymentQueryPort
import com.hoppingmall.order.refund.service.RefundCommandServiceImpl
import com.hoppingmall.order.refund.service.RefundEventPublisher
import com.hoppingmall.order.refund.service.RefundQueryService
import com.hoppingmall.order.support.MySqlJpaTestSupport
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
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal

@DisplayName("환불 요청·거절의 자유 입력 길이 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@Import(RefundCommandServiceImpl::class, StockConfirmationWindow::class)
class RefundTextLengthMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var refundCommandService: RefundCommandServiceImpl

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    @MockitoBean
    private lateinit var paymentQueryPort: PaymentQueryPort

    @MockitoBean
    private lateinit var refundEventPublisher: RefundEventPublisher

    private val objectMapper: ObjectMapper = Jackson2ObjectMapperBuilder.json()
        .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        .build()

    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM refund_items")
        jdbcTemplate.update("DELETE FROM refunds")
        jdbcTemplate.update("DELETE FROM shippings")
        mockMvc = MockMvcBuilders.standaloneSetup(RefundController(refundCommandService, mock<RefundQueryService>()))
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .setMessageConverters(MappingJackson2HttpMessageConverter(objectMapper))
            .setControllerAdvice(GlobalExceptionHandler(objectMapper))
            .build()
    }

    @AfterEach
    fun tearDown() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun 사유_상세가_256자면_DB에_닿기_전에_400과_reason_detail_필드_오류다() {
        val (orderId, itemId) = paidOrder()
        loginAs(BUYER_ID, "BUYER")

        mockMvc.post("/api/v1/refunds") {
            contentType = MediaType.APPLICATION_JSON
            content = refundBody(orderId, itemId, "CHANGE_OF_MIND", "가".repeat(256))
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("C001") }
            jsonPath("$.errors.length()") { value(1) }
            jsonPath("$.errors[0].field") { value("reason_detail") }
        }
        assertThat(refundCount()).isZero()
    }

    @Test
    fun 한글_255자_사유_상세는_받아서_그대로_저장한다() {
        val (orderId, itemId) = paidOrder()
        loginAs(BUYER_ID, "BUYER")

        mockMvc.post("/api/v1/refunds") {
            contentType = MediaType.APPLICATION_JSON
            content = refundBody(orderId, itemId, "CHANGE_OF_MIND", "가".repeat(255))
        }.andExpect {
            status { isOk() }
            jsonPath("$.code") { value("SUCCESS") }
        }
        assertThat(storedText("reason_detail")).hasSize(255)
    }

    @Test
    fun 거절_사유가_256자면_400과_rejection_reason_필드_오류이고_환불은_요청_상태로_남는다() {
        val refundId = requestedRefund()
        loginAs(SELLER_ID, "SELLER")

        mockMvc.patch("/api/v1/refunds/$refundId/reject") {
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(mapOf("rejection_reason" to "가".repeat(256)))
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("C001") }
            jsonPath("$.errors[0].field") { value("rejection_reason") }
        }
        assertThat(storedText("status")).isEqualTo("REQUESTED")
    }

    @Test
    fun 한글_255자_거절_사유는_받아서_그대로_저장한다() {
        val refundId = requestedRefund()
        loginAs(SELLER_ID, "SELLER")

        mockMvc.patch("/api/v1/refunds/$refundId/reject") {
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(mapOf("rejection_reason" to "가".repeat(255)))
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.status") { value("REJECTED") }
        }
        assertThat(storedText("rejection_reason")).hasSize(255)
    }

    private fun requestedRefund(): Long {
        val (orderId, itemId) = paidOrder()
        loginAs(BUYER_ID, "BUYER")
        mockMvc.post("/api/v1/refunds") {
            contentType = MediaType.APPLICATION_JSON
            content = refundBody(orderId, itemId, "DEFECTIVE", null)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.status") { value("REQUESTED") }
        }
        return jdbcTemplate.queryForObject("SELECT id FROM refunds", Long::class.java)!!
    }

    private fun refundBody(orderId: Long, itemId: Long, reason: String, reasonDetail: String?): String =
        objectMapper.writeValueAsString(
            mapOf(
                "order_id" to orderId,
                "reason" to reason,
                "reason_detail" to reasonDetail,
                "items" to listOf(mapOf("order_item_id" to itemId, "quantity" to 1))
            )
        )

    private fun paidOrder(): Pair<Long, Long> {
        val orderId = orderRepository.saveAndFlush(Order.create(buyerId = BUYER_ID, totalAmount = PRICE)).id!!
        val itemId = orderItemRepository.saveAndFlush(
            OrderItem.create(
                orderId = orderId, sellerId = SELLER_ID, productId = 100L,
                productName = "상품", productPrice = PRICE, quantity = 1
            )
        ).id!!
        jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId)
        whenever(paymentQueryPort.findByOrderId(orderId)).thenReturn(
            PaymentInfo(id = PAYMENT_ID, orderId = orderId, amount = PRICE, pointAmount = BigDecimal.ZERO, couponId = null, status = "SUCCESS")
        )
        return orderId to itemId
    }

    private fun loginAs(userId: Long, role: String) {
        val principal = UserPrincipal.of(userId, role)
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    private fun refundCount(): Long =
        jdbcTemplate.queryForObject("SELECT COUNT(*) FROM refunds", Long::class.java)!!

    private fun storedText(column: String): String =
        jdbcTemplate.queryForObject("SELECT $column FROM refunds", String::class.java)!!

    companion object {
        private const val BUYER_ID = 10L
        private const val SELLER_ID = 5L
        private const val PAYMENT_ID = 900L
        private val PRICE = BigDecimal("10000")
    }
}
