package com.hoppingmall.product.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import java.math.BigDecimal

@DisplayName("HTTP로 받는 환불 통계가 지키는 약속")
class HttpRefundStatisticsEntryContractTest : RefundStatisticsEntryContract() {

    override val caller = HttpRefundStatisticsCaller(productStatisticsCommandService, appliedRequestKeyGuard)

    @Test
    fun 요청_키가_없으면_바로_더한다() {
        assertThat(caller.refund(1L, 3, "12000")).isEqualTo(CallerAnswer.Done)

        verify(productStatisticsCommandService).incrementRefundStats(1L, 3, BigDecimal("12000"))
        verifyNoInteractions(appliedRequestKeyGuard)
    }
}
