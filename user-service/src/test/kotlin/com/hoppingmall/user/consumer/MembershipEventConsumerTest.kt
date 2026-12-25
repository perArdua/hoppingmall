package com.hoppingmall.user.consumer

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.hoppingmall.common.event.KafkaEventMapper
import com.hoppingmall.user.domain.MembershipEventLog
import com.hoppingmall.user.domain.MembershipPendingRevert
import com.hoppingmall.user.domain.enums.MembershipEventType
import com.hoppingmall.user.domain.enums.MembershipGrade
import com.hoppingmall.user.domain.repository.MembershipEventLogRepository
import com.hoppingmall.user.domain.repository.MembershipPendingRevertRepository
import com.hoppingmall.user.dto.response.MembershipResponse
import com.hoppingmall.user.service.MembershipCommandService
import com.hoppingmall.user.service.MembershipPendingRevertService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.Spy
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.dao.DataIntegrityViolationException
import java.math.BigDecimal
import java.time.LocalDateTime

@ExtendWith(MockitoExtension::class)
@DisplayName("MembershipEventConsumer 단위 테스트")
@DisplayNameGeneration(ReplaceUnderscores::class)
class MembershipEventConsumerTest {

    @Mock
    private lateinit var membershipCommandService: MembershipCommandService

    @Mock
    private lateinit var membershipEventLogRepository: MembershipEventLogRepository

    @Mock
    private lateinit var membershipPendingRevertRepository: MembershipPendingRevertRepository

    @Mock
    private lateinit var membershipPendingRevertService: MembershipPendingRevertService

    @Spy
    private var kafkaEventMapper: KafkaEventMapper =
        KafkaEventMapper(ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE))

    @InjectMocks
    private lateinit var membershipEventConsumer: MembershipEventConsumer

    private fun message(event: MembershipUpdateRequestEvent): String = ObjectMapper().writeValueAsString(event)

    private fun createEvent(
        eventId: String = "membership-TXN_123456",
        userId: Long = 1L,
        orderId: Long = 1L,
        paymentId: Long = 1L,
        amount: BigDecimal = BigDecimal("50000")
    ) = MembershipUpdateRequestEvent(eventId, userId, orderId, paymentId, amount)

    private fun revertMessage(
        eventId: String = "membership-revert-refund-11",
        userId: Long = 1L,
        orderId: Long = 1L,
        paymentId: Long = 1L,
        amount: BigDecimal = BigDecimal("30000")
    ): String = ObjectMapper().writeValueAsString(
        mapOf(
            "eventType" to "MembershipRevertRequested",
            "eventId" to eventId,
            "userId" to userId,
            "orderId" to orderId,
            "paymentId" to paymentId,
            "amount" to amount,
            "reason" to "REFUND",
            "refundId" to 11L
        )
    )

    private fun pendingRevert(eventId: String, amount: String) = MembershipPendingRevert(
        eventId = eventId,
        userId = 1L,
        paymentId = 1L,
        orderId = 1L,
        amount = BigDecimal(amount)
    )

    private fun membershipResponse() = MembershipResponse(
        id = 1L,
        userId = 1L,
        grade = MembershipGrade.BRONZE,
        gradeName = MembershipGrade.BRONZE.gradeName,
        totalSpent = BigDecimal("50000"),
        pointEarningRate = MembershipGrade.BRONZE.pointEarningRate,
        discountRate = MembershipGrade.BRONZE.discountRate,
        nextGrade = MembershipGrade.SILVER,
        amountToNextGrade = BigDecimal("50000"),
        createdAt = LocalDateTime.now(),
        updatedAt = null
    )

    @Test
    fun 멤버십_구매금액_업데이트_정상_처리() {
        val event = createEvent()

        whenever(membershipEventLogRepository.existsByEventId(event.eventId)).thenReturn(false)
        whenever(membershipCommandService.addPurchaseAmount(event.userId, event.amount))
            .thenReturn(membershipResponse())
        whenever(membershipEventLogRepository.save(any<MembershipEventLog>()))
            .thenAnswer { it.arguments[0] }

        membershipEventConsumer.handleMembershipUpdateRequest(message(event))

        verify(membershipCommandService).addPurchaseAmount(event.userId, event.amount)
        verify(membershipEventLogRepository).save(any<MembershipEventLog>())
    }

    @Test
    fun 중복_이벤트는_처리를_건너뛴다() {
        val event = createEvent()

        whenever(membershipEventLogRepository.existsByEventId(event.eventId)).thenReturn(true)

        membershipEventConsumer.handleMembershipUpdateRequest(message(event))

        verify(membershipCommandService, never()).addPurchaseAmount(any(), any())
        verify(membershipEventLogRepository, never()).save(any<MembershipEventLog>())
    }

    @Test
    fun DataIntegrityViolationException_발생_시_정상_종료() {
        val event = createEvent()

        whenever(membershipEventLogRepository.existsByEventId(event.eventId)).thenReturn(false, true)
        whenever(membershipCommandService.addPurchaseAmount(event.userId, event.amount))
            .thenReturn(membershipResponse())
        whenever(membershipEventLogRepository.save(any<MembershipEventLog>()))
            .thenThrow(DataIntegrityViolationException("duplicate"))

        membershipEventConsumer.handleMembershipUpdateRequest(message(event))

        verify(membershipCommandService).addPurchaseAmount(event.userId, event.amount)
    }

    @Test
    fun 더하기는_멤버십을_잠근_뒤에_처리_여부를_확인한다() {
        val event = createEvent()
        whenever(membershipEventLogRepository.existsByEventId(event.eventId)).thenReturn(true)

        membershipEventConsumer.handleMembershipUpdateRequest(message(event))

        inOrder(membershipCommandService, membershipEventLogRepository) {
            verify(membershipCommandService).lockMembership(event.userId)
            verify(membershipEventLogRepository).existsByEventId(event.eventId)
        }
    }

    @Test
    fun 먼저_와_있던_되돌리기는_더하기_뒤에_차례로_빼고_처리_기록을_남긴_다음_지운다() {
        val event = createEvent(amount = BigDecimal("150000"))
        val pendingReverts = listOf(
            pendingRevert("membership-revert-refund-11", "30000"),
            pendingRevert("membership-revert-refund-12", "60000")
        )
        whenever(membershipEventLogRepository.existsByEventId(any())).thenReturn(false)
        whenever(membershipPendingRevertRepository.findByPaymentIdOrderByIdAsc(event.paymentId)).thenReturn(pendingReverts)
        whenever(membershipCommandService.addPurchaseAmount(any(), any())).thenReturn(membershipResponse())
        whenever(membershipCommandService.revertPurchaseAmount(any(), any())).thenReturn(membershipResponse())
        whenever(membershipEventLogRepository.save(any<MembershipEventLog>())).thenAnswer { it.arguments[0] }

        membershipEventConsumer.handleMembershipUpdateRequest(message(event))

        inOrder(membershipCommandService, membershipPendingRevertRepository) {
            verify(membershipCommandService).lockMembership(event.userId)
            verify(membershipCommandService).addPurchaseAmount(event.userId, BigDecimal("150000"))
            verify(membershipCommandService).revertPurchaseAmount(event.userId, BigDecimal("30000"))
            verify(membershipCommandService).revertPurchaseAmount(event.userId, BigDecimal("60000"))
            verify(membershipPendingRevertRepository).deleteAll(pendingReverts)
        }
        val saved = argumentCaptor<MembershipEventLog>()
        verify(membershipEventLogRepository, times(3)).save(saved.capture())
        assertThat(saved.allValues.map { "${it.eventId}|${it.type}|${it.paymentId}|${it.orderId}" }).containsExactly(
            "membership-revert-refund-11|REVERT|1|1",
            "membership-revert-refund-12|REVERT|1|1",
            "membership-TXN_123456|PURCHASE|1|1"
        )
    }

    @Test
    fun 이미_처리_기록이_있는_되돌리기를_적어_둔_것은_다시_빼지_않고_지우기만_한다() {
        val event = createEvent()
        val pendingReverts = listOf(pendingRevert("membership-revert-refund-11", "30000"))
        whenever(membershipEventLogRepository.existsByEventId(event.eventId)).thenReturn(false)
        whenever(membershipEventLogRepository.existsByEventId("membership-revert-refund-11")).thenReturn(true)
        whenever(membershipPendingRevertRepository.findByPaymentIdOrderByIdAsc(event.paymentId)).thenReturn(pendingReverts)
        whenever(membershipCommandService.addPurchaseAmount(event.userId, event.amount)).thenReturn(membershipResponse())
        whenever(membershipEventLogRepository.save(any<MembershipEventLog>())).thenAnswer { it.arguments[0] }

        membershipEventConsumer.handleMembershipUpdateRequest(message(event))

        verify(membershipCommandService, never()).revertPurchaseAmount(any(), any())
        verify(membershipPendingRevertRepository).deleteAll(pendingReverts)
        verify(membershipEventLogRepository, times(1)).save(any<MembershipEventLog>())
    }

    @Test
    fun 더하기_기록이_없는_되돌리기는_멤버십을_잠근_뒤_금액을_적어_두고_예외로_끝난다() {
        whenever(membershipEventLogRepository.existsByEventId("membership-revert-refund-11")).thenReturn(false)
        whenever(membershipEventLogRepository.existsPurchaseByPaymentId(7L, MembershipEventType.PURCHASE)).thenReturn(false)

        assertThatThrownBy {
            membershipEventConsumer.handleMembershipUpdateRequest(
                revertMessage(userId = 3L, orderId = 5L, paymentId = 7L, amount = BigDecimal("30000"))
            )
        }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("같은 결제의 멤버십 더하기 기록이 아직 없어 되돌릴 금액을 적어 두고 더하기를 기다림: paymentId=7")

        inOrder(membershipCommandService, membershipEventLogRepository, membershipPendingRevertService) {
            verify(membershipCommandService).lockMembership(3L)
            verify(membershipEventLogRepository).existsByEventId("membership-revert-refund-11")
            verify(membershipEventLogRepository).existsPurchaseByPaymentId(7L, MembershipEventType.PURCHASE)
            verify(membershipPendingRevertService).recordIfAbsent("membership-revert-refund-11", 3L, 7L, 5L, BigDecimal("30000"))
        }
        verify(membershipCommandService, never()).revertPurchaseAmount(any(), any())
        verify(membershipEventLogRepository, never()).save(any<MembershipEventLog>())
    }

    @Test
    fun 더하기_기록이_있는_되돌리기는_빼고_처리_기록을_남긴_뒤_적어_둔_것이_있으면_지운다() {
        whenever(membershipEventLogRepository.existsByEventId("membership-revert-refund-11")).thenReturn(false)
        whenever(membershipEventLogRepository.existsPurchaseByPaymentId(1L, MembershipEventType.PURCHASE)).thenReturn(true)
        whenever(membershipCommandService.revertPurchaseAmount(1L, BigDecimal("30000"))).thenReturn(membershipResponse())
        whenever(membershipEventLogRepository.save(any<MembershipEventLog>())).thenAnswer { it.arguments[0] }

        membershipEventConsumer.handleMembershipUpdateRequest(revertMessage())

        verify(membershipPendingRevertService, never()).recordIfAbsent(any(), any(), any(), any(), any())
        inOrder(membershipCommandService, membershipEventLogRepository, membershipPendingRevertRepository) {
            verify(membershipCommandService).lockMembership(1L)
            verify(membershipCommandService).revertPurchaseAmount(1L, BigDecimal("30000"))
            verify(membershipEventLogRepository).save(any<MembershipEventLog>())
            verify(membershipPendingRevertRepository).deleteByEventId("membership-revert-refund-11")
        }
    }
}
