package com.hoppingmall.settlement.service

import com.hoppingmall.settlement.domain.Settlement
import com.hoppingmall.settlement.domain.SettlementItem
import com.hoppingmall.settlement.domain.repository.SettlementCarryOverRepository
import com.hoppingmall.settlement.domain.repository.SettlementItemRepository
import com.hoppingmall.settlement.domain.repository.SettlementRefundRepository
import com.hoppingmall.settlement.domain.repository.SettlementRepository
import com.hoppingmall.settlement.dto.request.CreateSettlementRequest
import com.hoppingmall.settlement.exception.SettlementAlreadyExistsException
import com.hoppingmall.settlement.exception.SettlementInvalidPeriodException
import com.hoppingmall.settlement.exception.SettlementNoSalesDataException
import com.hoppingmall.settlement.exception.SettlementNotFoundException
import com.hoppingmall.settlement.port.OrderItemInfo
import com.hoppingmall.settlement.port.OrderItemQueryPort
import com.hoppingmall.settlement.port.RefundInfo
import com.hoppingmall.settlement.port.RefundQueryPort
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.kotlin.any
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.quality.Strictness
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

@ExtendWith(MockitoExtension::class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("SettlementCommandServiceImpl")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
class SettlementCommandServiceImplTest {

    @Mock
    private lateinit var settlementRepository: SettlementRepository

    @Mock
    private lateinit var settlementItemRepository: SettlementItemRepository

    @Mock
    private lateinit var orderItemQueryPort: OrderItemQueryPort

    @Mock
    private lateinit var refundQueryPort: RefundQueryPort

    @Mock
    private lateinit var transactionManager: PlatformTransactionManager

    @Mock
    private lateinit var settlementRefundRepository: SettlementRefundRepository

    @Mock
    private lateinit var settlementCarryOverRepository: SettlementCarryOverRepository

    private lateinit var settlementCommandServiceImpl: SettlementCommandServiceImpl

    @BeforeEach
    fun setUp() {
        whenever(transactionManager.getTransaction(any())).thenReturn(SimpleTransactionStatus())
        settlementCommandServiceImpl = SettlementCommandServiceImpl(
            settlementRepository, settlementItemRepository, orderItemQueryPort, refundQueryPort, transactionManager,
            settlementRefundRepository, settlementCarryOverRepository
        )
    }

    @Test
    fun 정산_생성_시_매출과_환불을_조회하고_정산을_생성한다() {
        val request = CreateSettlementRequest(
            sellerId = 1L,
            periodStart = LocalDate.of(2026, 1, 1),
            periodEnd = LocalDate.of(2026, 1, 31),
            commissionRate = BigDecimal("0.05")
        )

        val orderItems = listOf(
            OrderItemInfo(
                id = 10L,
                orderId = 100L,
                sellerId = 1L,
                productId = 1L,
                productName = "상품A",
                productPrice = BigDecimal("50000"),
                quantity = 2,
                totalPrice = BigDecimal("100000")
            )
        )

        val refunds = listOf(
            RefundInfo(id = 20L, refundAmount = BigDecimal("10000"))
        )

        val settlement = Settlement.create(
            sellerId = 1L,
            periodStart = LocalDate.of(2026, 1, 1),
            periodEnd = LocalDate.of(2026, 1, 31),
            totalSalesAmount = BigDecimal("100000"),
            totalRefundAmount = BigDecimal("10000"),
            commissionRate = BigDecimal("0.05"),
            commissionAmount = BigDecimal("5000.00"),
            settlementAmount = BigDecimal("85000.00")
        )
        ReflectionTestUtils.setField(settlement, "id", 1L)

        whenever(settlementRepository.existsBySellerIdAndPeriodStartAndPeriodEnd(any(), any(), any())).thenReturn(false)
        whenever(orderItemQueryPort.findDeliveredItemsBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>())).thenReturn(orderItems)
        whenever(refundQueryPort.findCompletedBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>())).thenReturn(refunds)
        whenever(settlementRepository.save(any<Settlement>())).thenReturn(settlement)
        whenever(settlementItemRepository.saveAll(any<List<SettlementItem>>())).thenReturn(emptyList())

        val result = settlementCommandServiceImpl.createSettlement(request)

        assertThat(result.sellerId).isEqualTo(1L)
        assertThat(result.totalSalesAmount).isEqualByComparingTo(BigDecimal("100000"))
        assertThat(result.totalRefundAmount).isEqualByComparingTo(BigDecimal("10000"))
        verify(settlementRepository).save(any<Settlement>())
        verify(settlementItemRepository).saveAll(any<List<SettlementItem>>())
    }

    @Test
    fun 반품_배송비에는_수수료를_매기지_않고_판매자에게_모두_준다() {
        whenever(orderItemQueryPort.findDeliveredItemsBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>())).thenReturn(
            listOf(
                OrderItemInfo(
                    id = 10L, orderId = 100L, sellerId = 1L, productId = 1L, productName = "상품A",
                    productPrice = BigDecimal("53000"), quantity = 1, totalPrice = BigDecimal("53000")
                )
            )
        )
        whenever(refundQueryPort.findCompletedBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>()))
            .thenReturn(listOf(RefundInfo(id = 20L, refundAmount = BigDecimal("53000"), returnShippingFee = BigDecimal("3000"))))
        whenever(settlementRepository.save(any<Settlement>())).thenAnswer { invocation ->
            invocation.getArgument<Settlement>(0).also { ReflectionTestUtils.setField(it, "id", 1L) }
        }

        val result = settlementCommandServiceImpl.createSettlement(
            CreateSettlementRequest(
                sellerId = 1L,
                periodStart = LocalDate.of(2026, 1, 1),
                periodEnd = LocalDate.of(2026, 1, 31),
                commissionRate = BigDecimal("0.10")
            )
        )

        assertThat(result.commissionAmount).isEqualByComparingTo("0")
        assertThat(result.settlementAmount).isEqualByComparingTo("3000")
        assertThat(result.totalRefundAmount).isEqualByComparingTo("53000")
        assertThat(result.returnShippingFeeAmount).isEqualByComparingTo("3000")
    }

    @Test
    fun 앞_정산에서_이미_차감한_환불이_다시_잡혀도_반품_배송비를_또_주지_않는다() {
        whenever(orderItemQueryPort.findDeliveredItemsBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>())).thenReturn(
            listOf(
                OrderItemInfo(
                    id = 11L, orderId = 101L, sellerId = 1L, productId = 1L, productName = "상품A",
                    productPrice = BigDecimal("50000"), quantity = 1, totalPrice = BigDecimal("50000")
                )
            )
        )
        whenever(refundQueryPort.findCompletedBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>()))
            .thenReturn(listOf(RefundInfo(id = 20L, refundAmount = BigDecimal("53000"), returnShippingFee = BigDecimal("3000"))))
        whenever(settlementRefundRepository.findRefundIdsIn(listOf(20L))).thenReturn(listOf(20L))
        whenever(settlementRepository.save(any<Settlement>())).thenAnswer { invocation ->
            invocation.getArgument<Settlement>(0).also { ReflectionTestUtils.setField(it, "id", 2L) }
        }

        val result = settlementCommandServiceImpl.createSettlement(
            CreateSettlementRequest(
                sellerId = 1L,
                periodStart = LocalDate.of(2026, 2, 1),
                periodEnd = LocalDate.of(2026, 2, 28),
                commissionRate = BigDecimal("0.10")
            )
        )

        assertThat(result.returnShippingFeeAmount).isEqualByComparingTo("0")
        assertThat(result.settlementAmount).isEqualByComparingTo("45000")
    }

    @Test
    fun 지난_정산_기간의_판매가_반품되면_반품_배송비만큼_적은_금액을_다음_정산으로_넘긴다() {
        whenever(orderItemQueryPort.findDeliveredItemsBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>()))
            .thenReturn(emptyList())
        whenever(refundQueryPort.findCompletedBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>()))
            .thenReturn(listOf(RefundInfo(id = 20L, refundAmount = BigDecimal("53000"), returnShippingFee = BigDecimal("3000"))))
        whenever(settlementRepository.save(any<Settlement>())).thenAnswer { invocation ->
            invocation.getArgument<Settlement>(0).also { ReflectionTestUtils.setField(it, "id", 1L) }
        }

        val result = settlementCommandServiceImpl.createSettlement(
            CreateSettlementRequest(
                sellerId = 1L,
                periodStart = LocalDate.of(2026, 2, 1),
                periodEnd = LocalDate.of(2026, 2, 28),
                commissionRate = BigDecimal("0.10")
            )
        )

        assertThat(result.commissionAmount).isEqualByComparingTo("-5300")
        assertThat(result.settlementAmount).isEqualByComparingTo("0")
        assertThat(result.carryOverAmount).isEqualByComparingTo("44700")
    }

    @Test
    fun 정산_기간이_유효하지_않으면_예외가_발생한다() {
        val request = CreateSettlementRequest(
            sellerId = 1L,
            periodStart = LocalDate.of(2026, 1, 31),
            periodEnd = LocalDate.of(2026, 1, 1),
            commissionRate = BigDecimal("0.05")
        )

        assertThatThrownBy { settlementCommandServiceImpl.createSettlement(request) }
            .isInstanceOf(SettlementInvalidPeriodException::class.java)
    }

    @Test
    fun 이미_존재하는_정산이면_예외가_발생한다() {
        val request = CreateSettlementRequest(
            sellerId = 1L,
            periodStart = LocalDate.of(2026, 1, 1),
            periodEnd = LocalDate.of(2026, 1, 31),
            commissionRate = BigDecimal("0.05")
        )

        val orderItems = listOf(
            OrderItemInfo(
                id = 10L,
                orderId = 100L,
                sellerId = 1L,
                productId = 1L,
                productName = "상품A",
                productPrice = BigDecimal("50000"),
                quantity = 2,
                totalPrice = BigDecimal("100000")
            )
        )

        whenever(orderItemQueryPort.findDeliveredItemsBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>())).thenReturn(orderItems)
        whenever(refundQueryPort.findCompletedBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>())).thenReturn(emptyList())
        whenever(settlementRepository.existsBySellerIdAndPeriodStartAndPeriodEnd(any(), any(), any())).thenReturn(true)

        assertThatThrownBy { settlementCommandServiceImpl.createSettlement(request) }
            .isInstanceOf(SettlementAlreadyExistsException::class.java)
    }

    @Test
    fun 매출_데이터가_없으면_예외가_발생한다() {
        val request = CreateSettlementRequest(
            sellerId = 1L,
            periodStart = LocalDate.of(2026, 1, 1),
            periodEnd = LocalDate.of(2026, 1, 31),
            commissionRate = BigDecimal("0.05")
        )

        whenever(orderItemQueryPort.findDeliveredItemsBySellerAndPeriod(any(), any<LocalDateTime>(), any<LocalDateTime>())).thenReturn(emptyList())

        assertThatThrownBy { settlementCommandServiceImpl.createSettlement(request) }
            .isInstanceOf(SettlementNoSalesDataException::class.java)
    }

    @Test
    fun 정산_확인_시_상태가_변경된다() {
        val settlement = Settlement.create(
            sellerId = 1L,
            periodStart = LocalDate.of(2026, 1, 1),
            periodEnd = LocalDate.of(2026, 1, 31),
            totalSalesAmount = BigDecimal("100000"),
            totalRefundAmount = BigDecimal("0"),
            commissionRate = BigDecimal("0.05"),
            commissionAmount = BigDecimal("5000.00"),
            settlementAmount = BigDecimal("95000.00")
        )
        ReflectionTestUtils.setField(settlement, "id", 1L)

        whenever(settlementRepository.findWithLockById(1L)).thenReturn(settlement)

        val result = settlementCommandServiceImpl.confirmSettlement(1L)

        assertThat(result.status.name).isEqualTo("CONFIRMED")
    }

    @Test
    fun 정산_지급_시_상태가_변경된다() {
        val settlement = Settlement.create(
            sellerId = 1L,
            periodStart = LocalDate.of(2026, 1, 1),
            periodEnd = LocalDate.of(2026, 1, 31),
            totalSalesAmount = BigDecimal("100000"),
            totalRefundAmount = BigDecimal("0"),
            commissionRate = BigDecimal("0.05"),
            commissionAmount = BigDecimal("5000.00"),
            settlementAmount = BigDecimal("95000.00")
        )
        ReflectionTestUtils.setField(settlement, "id", 1L)
        settlement.confirm()

        whenever(settlementRepository.findWithLockById(1L)).thenReturn(settlement)

        val result = settlementCommandServiceImpl.paySettlement(1L)

        assertThat(result.status.name).isEqualTo("PAID")
    }

    @Test
    fun 존재하지_않는_정산_확인_시_예외가_발생한다() {
        whenever(settlementRepository.findWithLockById(any())).thenReturn(null)

        assertThatThrownBy { settlementCommandServiceImpl.confirmSettlement(999L) }
            .isInstanceOf(SettlementNotFoundException::class.java)
    }

    @Test
    fun 존재하지_않는_정산_지급_시_예외가_발생한다() {
        whenever(settlementRepository.findWithLockById(any())).thenReturn(null)

        assertThatThrownBy { settlementCommandServiceImpl.paySettlement(999L) }
            .isInstanceOf(SettlementNotFoundException::class.java)
    }
}
