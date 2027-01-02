package com.hoppingmall.proto

import com.google.protobuf.ByteString
import com.google.protobuf.UnknownFieldSet
import com.hoppingmall.order.grpc.CloseOrderResponse
import com.hoppingmall.order.grpc.CloseOrderResponse.OutcomeCase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test

@DisplayName("결과가 비어 있는 주문 닫기 응답을 부르는 쪽이 읽는 법")
@DisplayNameGeneration(ReplaceUnderscores::class)
class UnsetCloseOutcomeTest {

    @Test
    fun 결과가_없는_닫기_응답은_닫힘도_주문_없음도_아니라_OUTCOME_NOT_SET이다() {
        val unset = CloseOrderResponse.parseFrom(ByteArray(0))
        val closed = CloseOrderResponse.newBuilder().setClosed(CloseOrderResponse.Closed.getDefaultInstance()).build()

        assertThat(unset.outcomeCase).isEqualTo(OutcomeCase.OUTCOME_NOT_SET)
        assertThat(unset.hasClosed()).isFalse()
        assertThat(unset.hasNoOrder()).isFalse()
        assertThat(CloseOrderResponse.parseFrom(closed.toByteArray()).outcomeCase).isEqualTo(OutcomeCase.CLOSED)
        assertThat(unset.closed)
            .describedAs("outcomeCase를 보지 않고 closed를 바로 읽으면 닫힌 것처럼 보인다")
            .isEqualTo(closed.closed)
    }

    @Test
    fun 나중에_더한_결과를_옛_코드가_받으면_OUTCOME_NOT_SET으로_읽힌다() {
        val addedLater = UnknownFieldSet.newBuilder()
            .addField(LATER_FIELD, UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.EMPTY).build())
            .build()

        assertThat(CloseOrderResponse.parseFrom(addedLater.toByteArray()).outcomeCase).isEqualTo(OutcomeCase.OUTCOME_NOT_SET)
    }

    private companion object {
        const val LATER_FIELD = 100
    }
}
