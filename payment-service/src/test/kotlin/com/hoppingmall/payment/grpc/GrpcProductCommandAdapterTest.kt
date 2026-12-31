package com.hoppingmall.payment.grpc

import com.hoppingmall.payment.port.InventoryCommandPort
import com.hoppingmall.payment.port.ProductCommandServer
import com.hoppingmall.payment.port.ProductStatisticsPort
import com.hoppingmall.product.grpc.IncreaseStockRequest
import com.hoppingmall.product.grpc.InventoryCommandServiceGrpc
import com.hoppingmall.product.grpc.ProductStatisticsCommandServiceGrpc
import com.hoppingmall.product.grpc.applyRefundRequest
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.nio.channels.ClosedChannelException
import java.time.Duration

@DisplayName("환불의 재고 증가와 통계를 gRPC로 보내는 어댑터")
@DisplayNameGeneration(ReplaceUnderscores::class)
class GrpcProductCommandAdapterTest {

    @Volatile
    private var answer: () -> Unit = {}
    private val product = ProductCommandServer { answer() }
    private val inventory: InventoryCommandPort = GrpcInventoryCommandAdapter(product.inventoryStub)
    private val statistics: ProductStatisticsPort = GrpcProductStatisticsAdapter(product.statisticsStub)

    @AfterEach
    fun close() = product.close()

    @Test
    fun 재고_증가는_상품과_수량과_요청_키를_그대로_보낸다() {
        inventory.increaseStock(101L, 3, "refund-1-item-11")

        assertThat(product.increases).containsExactly(
            IncreaseStockRequest.newBuilder().setProductId(101L).setQuantity(3).setRequestKey("refund-1-item-11").build()
        )
    }

    @Test
    fun 통계의_금액과_정가는_자릿수를_잃지_않는_10진수_문자열이고_없는_정가는_싣지_않는다() {
        statistics.incrementRefundStats(101L, 2L, BigDecimal("1234567890123456.70"), "key-1-stat")
        statistics.incrementRefundStats(101L, 2L, BigDecimal("1E+4"), BigDecimal("9876543210987654.30"), "key-2-stat")
        statistics.incrementRefundStats(101L, 2L, BigDecimal("5000"), BigDecimal("0"), "key-3-stat")

        assertThat(product.refunds).containsExactly(
            applyRefundRequest {
                productId = 101L
                quantity = 2L
                amount = "1234567890123456.70"
                requestKey = "key-1-stat"
            },
            applyRefundRequest {
                productId = 101L
                quantity = 2L
                amount = "10000"
                productPrice = "9876543210987654.30"
                requestKey = "key-2-stat"
            },
            applyRefundRequest {
                productId = 101L
                quantity = 2L
                amount = "5000"
                productPrice = "0"
                requestKey = "key-3-stat"
            }
        )
        assertThat(product.refunds.map { it.hasProductPrice() }).containsExactly(false, true, true)
    }

    @ParameterizedTest
    @EnumSource(Status.Code::class, mode = EnumSource.Mode.EXCLUDE, names = ["OK"])
    fun 실패는_모두_한_번만_보내고_받은_상태_그대로_던진다(code: Status.Code) {
        answer = { throw code.toStatus().asRuntimeException() }

        assertThat(commands().map { Status.fromThrowable(catchThrowable(it)).code }).containsOnly(code)

        assertThat(product.increases).hasSize(1)
        assertThat(product.refunds).hasSize(2)
    }

    @Test
    fun 보내는_순간_연결이_닫혀도_다시_보내지_않고_던진다() {
        val closed = StatusRuntimeException(Status.UNKNOWN.withCause(ClosedChannelException()))
        val inventoryStub = mock<InventoryCommandServiceGrpc.InventoryCommandServiceBlockingStub>()
        val statisticsStub = mock<ProductStatisticsCommandServiceGrpc.ProductStatisticsCommandServiceBlockingStub>()
        whenever(inventoryStub.withDeadlineAfter(any(), any())).thenReturn(inventoryStub)
        whenever(statisticsStub.withDeadlineAfter(any(), any())).thenReturn(statisticsStub)
        whenever(inventoryStub.increaseStock(any())).thenThrow(closed)
        whenever(statisticsStub.applyRefund(any())).thenThrow(closed)

        val increase = catchThrowable { GrpcInventoryCommandAdapter(inventoryStub).increaseStock(101L, 3, "key-1") }
        val refund = catchThrowable {
            GrpcProductStatisticsAdapter(statisticsStub).incrementRefundStats(101L, 3L, BigDecimal("5000"), "key-1-stat")
        }

        assertThat(listOf(increase, refund)).containsOnly(closed)
        verify(inventoryStub, times(1)).increaseStock(any())
        verify(statisticsStub, times(1)).applyRefund(any())
    }

    @Test
    fun 부를_때마다_새_5초_기한을_준다() {
        commands().forEach { it() }
        product.timeLeft.clear()
        answer = { Thread.sleep(600) }

        repeat(2) { commands().forEach { it() } }

        assertThat(product.timeLeft).hasSize(6).allSatisfy {
            assertThat(it).isBetween(Duration.ofMillis(4_500), Duration.ofSeconds(5))
        }
    }

    private fun commands(): List<() -> Unit> = listOf(
        { inventory.increaseStock(101L, 3, "key-1") },
        { statistics.incrementRefundStats(101L, 3L, BigDecimal("5000"), "key-1-stat") },
        { statistics.incrementRefundStats(101L, 3L, BigDecimal("5000"), BigDecimal("3000"), "key-1-stat") }
    )
}
