package com.hoppingmall.proto

import com.google.protobuf.ByteString
import com.google.protobuf.UnknownFieldSet
import com.hoppingmall.product.grpc.BatchReserveStockResponse
import com.hoppingmall.product.grpc.BatchReserveStockResponse.OutcomeCase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test

@DisplayName("결과가 비어 있는 명령 응답을 부르는 쪽이 읽는 법")
@DisplayNameGeneration(ReplaceUnderscores::class)
class UnsetOutcomeTest {

    @Test
    fun 결과가_없는_예약_응답은_성공이_아니라_OUTCOME_NOT_SET이고_예약이_빈_성공과_구별된다() {
        val unset = BatchReserveStockResponse.getDefaultInstance()
        val reservedNothing = BatchReserveStockResponse.newBuilder()
            .setReserved(BatchReserveStockResponse.Reserved.getDefaultInstance())
            .build()

        assertThat(unset.outcomeCase).isEqualTo(OutcomeCase.OUTCOME_NOT_SET)
        assertThat(BatchReserveStockResponse.parseFrom(reservedNothing.toByteArray()).outcomeCase).isEqualTo(OutcomeCase.RESERVED)
        assertThat(unset.reserved)
            .describedAs("outcomeCase를 보지 않고 reserved를 바로 읽으면 예약이 없는 성공처럼 보인다")
            .isEqualTo(reservedNothing.reserved)
    }

    @Test
    fun 나중에_더한_결과를_옛_코드가_받으면_OUTCOME_NOT_SET으로_읽힌다() {
        val addedLater = UnknownFieldSet.newBuilder()
            .addField(LATER_FIELD, UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.EMPTY).build())
            .build()

        assertThat(BatchReserveStockResponse.parseFrom(addedLater.toByteArray()).outcomeCase).isEqualTo(OutcomeCase.OUTCOME_NOT_SET)
    }

    private companion object {
        const val LATER_FIELD = 100
    }
}
