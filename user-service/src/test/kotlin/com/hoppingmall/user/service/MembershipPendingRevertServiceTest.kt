package com.hoppingmall.user.service

import com.hoppingmall.user.domain.MembershipPendingRevert
import com.hoppingmall.user.domain.repository.MembershipPendingRevertRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal

@ExtendWith(MockitoExtension::class)
@DisplayName("MembershipPendingRevertService")
@DisplayNameGeneration(ReplaceUnderscores::class)
class MembershipPendingRevertServiceTest {

    @Mock
    private lateinit var membershipPendingRevertRepository: MembershipPendingRevertRepository

    @InjectMocks
    private lateinit var membershipPendingRevertService: MembershipPendingRevertService

    @Test
    fun 적어_둔_것이_없으면_되돌릴_금액을_적어_둔다() {
        whenever(membershipPendingRevertRepository.existsByEventId("membership-revert-refund-11")).thenReturn(false)
        whenever(membershipPendingRevertRepository.save(any<MembershipPendingRevert>())).thenAnswer { it.arguments[0] }

        membershipPendingRevertService.recordIfAbsent("membership-revert-refund-11", 3L, 7L, 5L, BigDecimal("30000"))

        val saved = argumentCaptor<MembershipPendingRevert>()
        verify(membershipPendingRevertRepository).save(saved.capture())
        assertThat(saved.firstValue)
            .extracting("eventId", "userId", "paymentId", "orderId", "amount")
            .containsExactly("membership-revert-refund-11", 3L, 7L, 5L, BigDecimal("30000"))
    }

    @Test
    fun 같은_되돌리기를_이미_적어_두었으면_다시_적지_않는다() {
        whenever(membershipPendingRevertRepository.existsByEventId("membership-revert-refund-11")).thenReturn(true)

        membershipPendingRevertService.recordIfAbsent("membership-revert-refund-11", 3L, 7L, 5L, BigDecimal("30000"))

        verify(membershipPendingRevertRepository, never()).save(any<MembershipPendingRevert>())
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1"])
    fun 금액이_0_이하이면_적어_두지_않고_예외를_던진다(amount: String) {
        assertThatThrownBy {
            membershipPendingRevertService.recordIfAbsent("membership-revert-refund-11", 3L, 7L, 5L, BigDecimal(amount))
        }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("되돌릴 금액은 0보다 커야 합니다")

        verifyNoInteractions(membershipPendingRevertRepository)
    }
}
