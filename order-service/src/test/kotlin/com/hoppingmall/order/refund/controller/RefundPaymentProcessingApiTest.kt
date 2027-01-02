package com.hoppingmall.order.refund.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.hoppingmall.common.GlobalExceptionHandler
import com.hoppingmall.common.UserPrincipal
import com.hoppingmall.idempotency.IdempotencyAspect
import com.hoppingmall.idempotency.IdempotencyRecord
import com.hoppingmall.idempotency.IdempotencyService
import com.hoppingmall.order.refund.dto.response.RefundResponse
import com.hoppingmall.order.refund.enum.RefundReason
import com.hoppingmall.order.refund.enum.RefundStatus
import com.hoppingmall.order.refund.exception.RefundException
import com.hoppingmall.order.refund.exception.RefundPaymentProcessingException
import com.hoppingmall.order.refund.exception.RefundPaymentProcessingExceptionHandler
import com.hoppingmall.order.refund.exception.code.RefundErrorCode
import com.hoppingmall.order.refund.service.RefundCommandService
import com.hoppingmall.order.refund.service.RefundQueryService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.redisson.api.RLock
import org.redisson.api.RedissonClient
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory
import org.springframework.http.MediaType
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.request.RequestContextHolder
import java.math.BigDecimal
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap

@DisplayName("재고 확정 전 환불 거절 409 응답 API")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class RefundPaymentProcessingApiTest {

    private val refundCommandService: RefundCommandService = mock()
    private val idempotencyService: IdempotencyService = mock()
    private val redissonClient: RedissonClient = mock()
    private val records = ConcurrentHashMap<String, IdempotencyRecord>()

    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        val lock: RLock = mock()
        whenever(redissonClient.getLock(any<String>())).thenReturn(lock)
        whenever(lock.tryLock(any(), any(), any())).thenReturn(true)
        whenever(lock.isHeldByCurrentThread).thenReturn(true)
        whenever(idempotencyService.findByKey(any())).thenAnswer { records[it.getArgument<String>(0)] }
        whenever(idempotencyService.save(any(), any(), any(), any(), any(), any(), any())).thenAnswer {
            IdempotencyRecord(
                idempotencyKey = it.getArgument(0), httpMethod = it.getArgument(1), endpoint = it.getArgument(2),
                responseStatus = it.getArgument(3), responseBody = it.getArgument(4),
                expiresAt = LocalDateTime.now().plusHours(it.getArgument<Long>(6)), requestFingerprint = it.getArgument(5)
            ).also { record -> records[record.idempotencyKey] = record }
        }
        val snakeCase = Jackson2ObjectMapperBuilder.json()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build<ObjectMapper>()
        val controller: RefundController = AspectJProxyFactory(RefundController(refundCommandService, mock<RefundQueryService>()))
            .apply {
                isProxyTargetClass = true
                addAspect(IdempotencyAspect(idempotencyService, redissonClient, snakeCase))
            }
            .getProxy()
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
            .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
            .setMessageConverters(MappingJackson2HttpMessageConverter(snakeCase))
            .setControllerAdvice(GlobalExceptionHandler(), RefundPaymentProcessingExceptionHandler())
            .build()
        val principal = UserPrincipal.of(USER_ID, "BUYER")
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    }

    @AfterEach
    fun clearContexts() {
        SecurityContextHolder.clearContext()
        RequestContextHolder.resetRequestAttributes()
    }

    @Test
    fun 전체_취소할_수_있는_주문의_환불_거절은_409_RFD019와_Retry_After를_준다() {
        givenRequestRefused(RefundErrorCode.REFUND_PAYMENT_PROCESSING, retryAfterSeconds = 7)

        requestRefund().andExpect {
            status { isConflict() }
            header { string("Retry-After", "7") }
            jsonPath("$.code") { value("RFD019") }
            jsonPath("$.message") {
                value("결제를 처리하고 있어 아직 환불을 요청할 수 없습니다. 처리가 끝난 뒤 다시 요청해 주세요. 주문 전체 취소는 지금 할 수 있습니다.")
            }
            jsonPath("$.data") { value(null) }
        }
    }

    @Test
    fun 전체_취소할_수_없는_주문의_환불_거절은_취소를_말하지_않는_409_RFD020을_준다() {
        givenRequestRefused(RefundErrorCode.REFUND_PAYMENT_PROCESSING_NOT_CANCELLABLE, retryAfterSeconds = 60)

        requestRefund().andExpect {
            status { isConflict() }
            header { string("Retry-After", "60") }
            jsonPath("$.code") { value("RFD020") }
            jsonPath("$.message") { value("결제를 처리하고 있어 아직 환불을 요청할 수 없습니다. 처리가 끝난 뒤 다시 요청해 주세요.") }
        }
    }

    @Test
    fun 거절된_환불_요청은_같은_멱등성_키로_다시_보내면_처리된다() {
        whenever(refundCommandService.requestRefund(eq(USER_ID), any()))
            .thenThrow(RefundPaymentProcessingException(RefundErrorCode.REFUND_PAYMENT_PROCESSING, 1))
            .thenReturn(completedRefund())

        requestRefund().andExpect { status { isConflict() } }
        verify(idempotencyService, never()).save(any(), any(), any(), any(), any(), any(), any())
        requestRefund().andExpect {
            status { isOk() }
            jsonPath("$.data.status") { value("COMPLETED") }
        }
        requestRefund().andExpect { status { isOk() } }

        verify(refundCommandService, times(2)).requestRefund(eq(USER_ID), any())
    }

    @Test
    fun 판매자의_승인_거절은_409_RFD021과_Retry_After를_주고_같은_키로_다시_승인할_수_있다() {
        whenever(refundCommandService.approveRefund(REFUND_ID, USER_ID))
            .thenThrow(RefundPaymentProcessingException(RefundErrorCode.REFUND_APPROVAL_PAYMENT_PROCESSING, 3))
            .thenReturn(completedRefund())

        approveRefund().andExpect {
            status { isConflict() }
            header { string("Retry-After", "3") }
            jsonPath("$.code") { value("RFD021") }
            jsonPath("$.message") {
                value("주문의 결제를 처리하고 있어 아직 환불을 승인할 수 없습니다. 처리가 끝난 뒤 다시 승인해 주세요. 거절은 지금 할 수 있습니다.")
            }
        }
        approveRefund().andExpect { status { isOk() } }
    }

    @Test
    fun 취소된_주문의_승인_거절은_409_RFD022이고_Retry_After가_없다() {
        whenever(refundCommandService.approveRefund(REFUND_ID, USER_ID))
            .thenThrow(RefundException(RefundErrorCode.REFUND_ORDER_CANCELLED))

        approveRefund().andExpect {
            status { isConflict() }
            header { doesNotExist("Retry-After") }
            jsonPath("$.code") { value("RFD022") }
            jsonPath("$.message") { value("이미 취소된 주문의 환불은 승인할 수 없습니다. 이 환불은 거절해 주세요.") }
        }
    }

    private fun givenRequestRefused(errorCode: RefundErrorCode, retryAfterSeconds: Long) {
        whenever(refundCommandService.requestRefund(eq(USER_ID), any()))
            .thenThrow(RefundPaymentProcessingException(errorCode, retryAfterSeconds))
    }

    private fun requestRefund(): ResultActionsDsl = mockMvc.post("/api/v1/refunds") {
        header("X-User-Id", USER_ID)
        header("Idempotency-Key", "refund-key-1")
        contentType = MediaType.APPLICATION_JSON
        content = """{"order_id":10,"reason":"CHANGE_OF_MIND","items":[{"order_item_id":1,"quantity":1}]}"""
    }

    private fun approveRefund(): ResultActionsDsl = mockMvc.patch("/api/v1/refunds/$REFUND_ID/approve") {
        header("X-User-Id", USER_ID)
        header("Idempotency-Key", "approve-key-1")
    }

    private fun completedRefund(): RefundResponse {
        val now = LocalDateTime.of(2026, 12, 28, 9, 0)
        return RefundResponse(
            id = REFUND_ID, orderId = 10L, paymentId = 20L, buyerId = USER_ID, sellerId = 5L,
            status = RefundStatus.COMPLETED, reason = RefundReason.CHANGE_OF_MIND, reasonDetail = null,
            refundAmount = BigDecimal("10000"), isFullRefund = false, rejectionReason = null, approvedBy = USER_ID,
            completedAt = now, createdAt = now, updatedAt = now, items = emptyList()
        )
    }

    companion object {
        private const val USER_ID = 1L
        private const val REFUND_ID = 1L
    }
}
