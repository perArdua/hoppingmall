package com.hoppingmall.product.internal

import com.hoppingmall.product.grpc.GrpcProductStatisticsCommandService
import com.hoppingmall.product.grpc.InventoryCommandServerPerClass
import com.hoppingmall.product.product.domain.ProductStatistics
import com.hoppingmall.product.product.domain.repository.ProductStatisticsRepository
import com.hoppingmall.product.product.service.ProductStatisticsCommandService
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.springframework.beans.factory.annotation.Autowired
import java.math.BigDecimal
import java.util.UUID

@DisplayName("환불 통계 정가 기준 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class RefundStatisticsProductPriceMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var grpcProductStatisticsCommandService: GrpcProductStatisticsCommandService

    @Autowired
    private lateinit var productStatisticsRepository: ProductStatisticsRepository

    @Autowired
    private lateinit var productStatisticsCommandService: ProductStatisticsCommandService

    private lateinit var caller: GrpcRefundStatisticsCaller

    @BeforeEach
    fun connect() {
        caller = GrpcRefundStatisticsCaller(server.serving(grpcProductStatisticsCommandService))
    }

    @BeforeEach
    fun cleanStatistics() {
        jdbcTemplate.update("DELETE FROM product_statistics WHERE product_id = ?", PRODUCT_ID)
        productStatisticsRepository.saveAndFlush(
            ProductStatistics.create(productId = PRODUCT_ID, productName = "정가 환불 상품", sellerId = 1L, categoryId = 1L)
        )
    }

    @Test
    fun 쿠폰을_쓴_주문을_전부_환불하면_정가로_빼서_순매출이_0이_된다() {
        productStatisticsCommandService.incrementSalesStats(PRODUCT_ID, 2L, BigDecimal("20000"))

        refundStats(quantity = 2, amount = "14000", productPrice = "10000")

        assertThat(column("total_refund_amount")).isEqualByComparingTo("20000")
        assertThat(column("net_revenue")).isEqualByComparingTo("0")
    }

    @Test
    fun 일부_수량만_환불하면_정가_곱하기_환불_수량만큼_뺀다() {
        productStatisticsCommandService.incrementSalesStats(PRODUCT_ID, 3L, BigDecimal("30000"))

        refundStats(quantity = 1, amount = "7000", productPrice = "10000")

        assertThat(column("total_refund_amount")).isEqualByComparingTo("10000")
        assertThat(column("net_revenue")).isEqualByComparingTo("20000")
    }

    @Test
    fun 정가가_없는_요청은_환불_금액으로_뺀다() {
        productStatisticsCommandService.incrementSalesStats(PRODUCT_ID, 2L, BigDecimal("20000"))

        refundStats(quantity = 2, amount = "14000", productPrice = null)

        assertThat(column("total_refund_amount")).isEqualByComparingTo("14000")
        assertThat(column("net_revenue")).isEqualByComparingTo("6000")
    }

    private fun refundStats(quantity: Long, amount: String, productPrice: String?) {
        assertThat(caller.refund(PRODUCT_ID, quantity, amount, productPrice, "refund-price-${UUID.randomUUID()}"))
            .isEqualTo(CallerAnswer.Done)
    }

    private fun column(name: String): BigDecimal =
        jdbcTemplate.queryForObject(
            "SELECT $name FROM product_statistics WHERE product_id = ?",
            BigDecimal::class.java,
            PRODUCT_ID
        )!!

    companion object {
        @JvmField
        @RegisterExtension
        val server = InventoryCommandServerPerClass()

        private const val PRODUCT_ID = 7381L
    }
}
