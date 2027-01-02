package com.hoppingmall.common.event

import org.apache.avro.Schema
import org.apache.avro.SchemaCompatibility
import org.apache.avro.SchemaCompatibility.SchemaCompatibilityType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test

@DisplayName("알림 이벤트 스키마의 알림 종류")
@DisplayNameGeneration(ReplaceUnderscores::class)
class NotificationEventSchemaCompatibilityTest {

    private val current: Schema = NotificationEvent.getClassSchema()

    private fun typeSymbols(schema: Schema): List<String> = schema.getField("type").schema().enumSymbols

    private fun previousSchema(): Schema =
        Schema.Parser().parse(current.toString().replace(",\"$ORDER_CANCELLED\"", ""))

    @Test
    fun 주문_취소와_주문_취소_실패_종류가_결제_취소와_따로_있다() {
        assertThat(typeSymbols(current)).contains(ORDER_CANCELLED, "ORDER_CANCEL_FAILED", "PAYMENT_CANCELLED")
    }

    @Test
    fun 새_종류는_끝에_붙어_기존_종류의_순서가_그대로다() {
        assertThat(typeSymbols(current).last()).isEqualTo(ORDER_CANCELLED)
        assertThat(typeSymbols(current).dropLast(1)).isEqualTo(typeSymbols(previousSchema()))
    }

    @Test
    fun 새_스키마는_새_종류가_없던_스키마로_쓴_기록을_읽을_수_있다() {
        val result = SchemaCompatibility.checkReaderWriterCompatibility(current, previousSchema())

        assertThat(result.type).isEqualTo(SchemaCompatibilityType.COMPATIBLE)
    }

    companion object {
        private const val ORDER_CANCELLED = "ORDER_CANCELLED"
    }
}
