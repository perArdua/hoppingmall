package com.hoppingmall.proto

import com.google.protobuf.ByteString
import com.google.protobuf.UnknownFieldSet
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponse
import com.hoppingmall.payment.grpc.CancelPaymentByOrderResponse.OutcomeCase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test

@DisplayName("결과가 비어 있는 결제 취소 응답을 부르는 쪽이 읽는 법")
@DisplayNameGeneration(ReplaceUnderscores::class)
class UnsetCancelOutcomeTest {

    @Test
    fun 결과가_없는_취소_응답은_결제_없음도_취소됨도_아니라_OUTCOME_NOT_SET이다() {
        val unset = CancelPaymentByOrderResponse.parseFrom(ByteArray(0))
        val noPayment = CancelPaymentByOrderResponse.newBuilder()
            .setNoPayment(CancelPaymentByOrderResponse.NoPayment.getDefaultInstance())
            .build()

        assertThat(unset.outcomeCase).isEqualTo(OutcomeCase.OUTCOME_NOT_SET)
        assertThat(unset.hasNoPayment()).isFalse()
        assertThat(unset.hasCancelled()).isFalse()
        assertThat(CancelPaymentByOrderResponse.parseFrom(noPayment.toByteArray()).outcomeCase).isEqualTo(OutcomeCase.NO_PAYMENT)
        assertThat(unset.noPayment)
            .describedAs("outcomeCase를 보지 않고 noPayment를 바로 읽으면 결제 없음처럼 보인다")
            .isEqualTo(noPayment.noPayment)
    }

    @Test
    fun 나중에_더한_결과를_옛_코드가_받으면_OUTCOME_NOT_SET으로_읽힌다() {
        val addedLater = UnknownFieldSet.newBuilder()
            .addField(LATER_FIELD, UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.EMPTY).build())
            .build()

        assertThat(CancelPaymentByOrderResponse.parseFrom(addedLater.toByteArray()).outcomeCase).isEqualTo(OutcomeCase.OUTCOME_NOT_SET)
    }

    private companion object {
        const val LATER_FIELD = 100
    }
}
