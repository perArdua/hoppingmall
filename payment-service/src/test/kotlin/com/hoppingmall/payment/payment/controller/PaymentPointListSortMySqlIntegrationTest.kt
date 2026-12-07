package com.hoppingmall.payment.payment.controller

import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.domain.repository.PaymentRepository
import com.hoppingmall.payment.payment.enum.PaymentMethod
import com.hoppingmall.payment.payment.service.PaymentCommandService
import com.hoppingmall.payment.payment.service.PaymentQueryServiceImpl
import com.hoppingmall.payment.point.controller.PointController
import com.hoppingmall.payment.point.domain.PointHistory
import com.hoppingmall.payment.point.domain.PointHistoryRepository
import com.hoppingmall.payment.point.enum.PointType
import com.hoppingmall.payment.point.service.PointQueryServiceImpl
import com.hoppingmall.payment.support.MySqlJpaTestSupport
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.data.web.SortHandlerMethodArgumentResolver
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.math.BigDecimal

@DisplayName("결제·포인트 내역 목록 정렬 MySQL 통합 테스트")
@DisplayNameGeneration(ReplaceUnderscores::class)
@Import(PaymentController::class, PaymentQueryServiceImpl::class, PointController::class, PointQueryServiceImpl::class)
class PaymentPointListSortMySqlIntegrationTest : MySqlJpaTestSupport() {

    @MockitoBean
    private lateinit var paymentCommandService: PaymentCommandService

    @Autowired
    private lateinit var paymentController: PaymentController

    @Autowired
    private lateinit var pointController: PointController

    @Autowired
    private lateinit var paymentRepository: PaymentRepository

    @Autowired
    private lateinit var pointHistoryRepository: PointHistoryRepository

    private lateinit var mockMvc: MockMvc

    private lateinit var savedIds: Map<String, List<Long>>

    @BeforeEach
    fun setUp() {
        jdbcTemplate.update("DELETE FROM payments")
        jdbcTemplate.update("DELETE FROM point_histories")
        mockMvc = MockMvcBuilders.standaloneSetup(paymentController, pointController)
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver(), SortHandlerMethodArgumentResolver())
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        paymentRepository.save(Payment.create(OTHER_ORDER_ID, OTHER_USER_ID, BigDecimal("1000"), PaymentMethod.CREDIT_CARD))
        pointHistoryRepository.save(PointHistory(userId = OTHER_USER_ID, amount = BigDecimal("10"), type = PointType.EARN))
        savedIds = mapOf(
            PAYMENTS to (1..ROWS).map { index ->
                paymentRepository.save(Payment.create(index.toLong(), USER_ID, BigDecimal("1000"), PaymentMethod.CREDIT_CARD)).id!!
            },
            POINT_HISTORY to (1..ROWS).map {
                pointHistoryRepository.save(PointHistory(userId = USER_ID, amount = BigDecimal("10"), type = PointType.EARN)).id!!
            }
        )
        val principal = UserPrincipal.of(USER_ID, "BUYER")
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    @AfterEach
    fun clearPrincipal() {
        SecurityContextHolder.clearContext()
    }

    private fun listIds(path: String, sort: String?): List<Long> {
        val body = mockMvc.get(path) { sort?.let { param("sort", it) } }
            .andExpect { status { isOk() } }
            .andReturn().response.contentAsString
        return JsonPath.read<List<Number>>(body, "$.data.content[*].id").map { it.toLong() }
    }

    @ParameterizedTest
    @ValueSource(strings = [PAYMENTS, POINT_HISTORY])
    fun 정렬_없이_조회하면_최신순이다(path: String) {
        assertThat(listIds(path, null)).containsExactlyElementsOf(savedIds.getValue(path).reversed())
    }

    @ParameterizedTest
    @ValueSource(strings = [PAYMENTS, POINT_HISTORY])
    fun createdAt_오름차순과_내림차순이_서로_반대_순서다(path: String) {
        assertThat(listIds(path, "createdAt,asc")).containsExactlyElementsOf(savedIds.getValue(path))
        assertThat(listIds(path, "createdAt,desc")).containsExactlyElementsOf(savedIds.getValue(path).reversed())
    }

    @ParameterizedTest
    @ValueSource(strings = [PAYMENTS, POINT_HISTORY])
    fun id_오름차순을_따른다(path: String) {
        assertThat(listIds(path, "id,asc")).containsExactlyElementsOf(savedIds.getValue(path))
    }

    @ParameterizedTest
    @CsvSource("$PAYMENTS,amount,desc", "$POINT_HISTORY,amount,asc", "$PAYMENTS,created_at,desc")
    fun 허용하지_않은_정렬_속성은_400_C001과_sort_필드_오류다(path: String, property: String, direction: String) {
        mockMvc.get(path) { param("sort", "$property,$direction") }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("C001") }
            jsonPath("$.errors[0].field") { value("sort") }
        }
    }

    @ParameterizedTest
    @CsvSource("payments,idx_payments_user_id", "point_histories,idx_point_histories_user_id")
    fun 최신순_조회는_user_id_인덱스를_거꾸로_읽고_따로_정렬하지_않는다(table: String, index: String) {
        val plan = jdbcTemplate.queryForList(
            "EXPLAIN SELECT t.id FROM $table t WHERE t.user_id = ? ORDER BY t.id DESC LIMIT 11",
            USER_ID
        ).single()

        assertThat(plan["key"]).isEqualTo(index)
        assertThat(plan["Extra"]?.toString().orEmpty())
            .withFailMessage { "최신순 조회가 파일 정렬을 한다: $plan" }
            .doesNotContain("filesort")
    }

    companion object {
        private const val PAYMENTS = "/api/v1/payments"
        private const val POINT_HISTORY = "/api/v1/points/my-history"
        private const val ROWS = 4
        private const val USER_ID = 7L
        private const val OTHER_USER_ID = 99L
        private const val OTHER_ORDER_ID = 900L
    }
}
