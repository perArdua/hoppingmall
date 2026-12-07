package com.hoppingmall.payment.coupon.domain

import com.hoppingmall.common.time.ServiceTimeZone
import com.hoppingmall.payment.coupon.enum.DiscountType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

@DisplayName("UTC 컨테이너에서 뜬 서비스의 쿠폰 유효 기간")
@DisplayNameGeneration(ReplaceUnderscores::class)
class CouponServiceTimeZoneTest {

    private val originalTimeZone: TimeZone = TimeZone.getDefault()

    @BeforeEach
    fun startServiceInUtcContainer() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        ServiceTimeZone.apply()
    }

    @AfterEach
    fun restoreTimeZone() {
        TimeZone.setDefault(originalTimeZone)
    }

    private fun coupon(validFrom: LocalDateTime, validTo: LocalDateTime): Coupon =
        Coupon.create(
            name = "오늘 0시 시작 쿠폰",
            code = "KST-TODAY",
            discountType = DiscountType.FIXED_AMOUNT,
            discountValue = BigDecimal("1000"),
            minOrderAmount = BigDecimal.ZERO,
            maxDiscountAmount = null,
            totalQuantity = 10,
            validFrom = validFrom,
            validTo = validTo
        )

    @Test
    fun 한국_시각으로_1분_전에_시작한_쿠폰은_지금_쓸_수_있다() {
        val koreaNow = LocalDateTime.now(KST)

        val coupon = coupon(validFrom = koreaNow.minusMinutes(1), validTo = koreaNow.plusDays(1))

        assertThat(coupon.isValid()).isTrue()
    }

    @Test
    fun 한국_시각으로_1분_전에_끝난_쿠폰은_만료되어_쓸_수_없다() {
        val koreaNow = LocalDateTime.now(KST)

        val coupon = coupon(validFrom = koreaNow.minusDays(1), validTo = koreaNow.minusMinutes(1))

        assertThat(coupon.isExpired()).isTrue()
        assertThat(coupon.isValid()).isFalse()
    }

    companion object {
        private val KST: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
