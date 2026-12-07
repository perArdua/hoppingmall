package com.hoppingmall.order.refund.controller

import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.order.refund.domain.Refund
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.RefundRepository
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.service.RefundCommandService
import com.hoppingmall.order.refund.service.RefundQueryServiceImpl
import com.hoppingmall.order.support.MySqlJpaTestSupport
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.web.SortHandlerMethodArgumentResolver
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal

@DisplayName("환불 목록 정렬 MySQL 통합 테스트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class RefundListSortMySqlIntegrationTest : MySqlJpaTestSupport() {

    @Autowired
    private lateinit var refundRepository: RefundRepository

    @Autowired
    private lateinit var refundItemRepository: RefundItemRepository

    @Autowired
    private lateinit var orderRepository: OrderRepository

    @Autowired
    private lateinit var orderItemRepository: OrderItemRepository

    private lateinit var mockMvc: MockMvc

    private lateinit var savedIds: List<Long>

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM refunds")
        val refundController = RefundController(
            mock<RefundCommandService>(),
            RefundQueryServiceImpl(refundRepository, refundItemRepository, orderRepository, orderItemRepository)
        )
        mockMvc = MockMvcBuilders.standaloneSetup(refundController)
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver(), SortHandlerMethodArgumentResolver())
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        refundRepository.save(refund(buyerId = OTHER_USER_ID, sellerId = OTHER_USER_ID, orderId = 900L))
        savedIds = (1..ROWS).map { index ->
            refundRepository.save(refund(buyerId = BUYER_ID, sellerId = SELLER_ID, orderId = index.toLong())).id!!
        }
    }

    @AfterEach
    fun clearPrincipal() {
        SecurityContextHolder.clearContext()
    }

    private fun refund(buyerId: Long, sellerId: Long, orderId: Long): Refund =
        Refund.create(
            orderId = orderId,
            paymentId = orderId,
            buyerId = buyerId,
            sellerId = sellerId,
            reason = RefundReason.CHANGE_OF_MIND,
            reasonDetail = null,
            refundAmount = BigDecimal("1000"),
            isFullRefund = true
        )

    private fun loginAs(userId: Long, role: String) {
        val principal = UserPrincipal.of(userId, role)
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    private fun listIds(path: String, sort: String?): List<Long> {
        val body = mockMvc.get(path) { sort?.let { param("sort", it) } }
            .andExpect { status { isOk() } }
            .andReturn().response.contentAsString
        return JsonPath.read<List<Number>>(body, "$.data.content[*].id").map { it.toLong() }
    }

    @Test
    fun 정렬_없이_내_환불_목록을_조회하면_최신순이다() {
        loginAs(BUYER_ID, "BUYER")

        assertThat(listIds("/api/v1/refunds/my", null)).containsExactlyElementsOf(savedIds.reversed())
    }

    @Test
    fun 내_환불_목록은_createdAt_방향을_따른다() {
        loginAs(BUYER_ID, "BUYER")

        assertThat(listIds("/api/v1/refunds/my", "createdAt,asc")).containsExactlyElementsOf(savedIds)
        assertThat(listIds("/api/v1/refunds/my", "createdAt,desc")).containsExactlyElementsOf(savedIds.reversed())
    }

    @Test
    fun 판매자_환불_목록도_기본은_최신순이고_id_방향을_따른다() {
        loginAs(SELLER_ID, "SELLER")

        assertThat(listIds("/api/v1/refunds/seller", null)).containsExactlyElementsOf(savedIds.reversed())
        assertThat(listIds("/api/v1/refunds/seller", "id,asc")).containsExactlyElementsOf(savedIds)
    }

    @ParameterizedTest
    @ValueSource(strings = ["/api/v1/refunds/my", "/api/v1/refunds/seller"])
    fun 허용하지_않은_정렬_속성은_400_C001과_sort_필드_오류다(path: String) {
        loginAs(BUYER_ID, "BUYER")

        mockMvc.get(path) { param("sort", "refundAmount,desc") }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("C001") }
            jsonPath("$.errors[0].field") { value("sort") }
        }
    }

    @Test
    fun 최신순_조회는_buyer_id_인덱스를_거꾸로_읽고_따로_정렬하지_않는다() {
        val plan = jdbcTemplate.queryForList(
            "EXPLAIN SELECT r.id FROM refunds r WHERE r.buyer_id = ? ORDER BY r.id DESC LIMIT 11",
            BUYER_ID
        ).single()

        assertThat(plan["key"]).isEqualTo("idx_refunds_buyer_id")
        assertThat(plan["Extra"]?.toString().orEmpty())
            .withFailMessage { "최신순 조회가 파일 정렬을 한다: $plan" }
            .doesNotContain("filesort")
    }

    companion object {
        private const val ROWS = 4
        private const val BUYER_ID = 7L
        private const val SELLER_ID = 9L
        private const val OTHER_USER_ID = 99L
    }
}
