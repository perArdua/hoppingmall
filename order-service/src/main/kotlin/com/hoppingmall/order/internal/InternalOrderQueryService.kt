package com.hoppingmall.order.internal

import com.hoppingmall.order.order.domain.OrderItem
import com.hoppingmall.order.order.domain.repository.OrderItemRepository
import com.hoppingmall.order.order.domain.repository.OrderRepository
import com.hoppingmall.order.refund.config.RefundPolicyProperties
import com.hoppingmall.order.refund.domain.RefundDeadline
import com.hoppingmall.order.refund.domain.repository.RefundItemRepository
import com.hoppingmall.order.refund.domain.repository.SettlementRefundProjection
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime

@Service
class InternalOrderQueryService(
    private val orderRepository: OrderRepository,
    private val orderItemRepository: OrderItemRepository,
    private val refundItemRepository: RefundItemRepository
) {

    @Value("\${order.terminal.retention-days:30}")
    private var terminalRetentionDays: Long = 30

    @Autowired(required = false)
    private var refundPolicy: RefundPolicyProperties = RefundPolicyProperties()

    fun findOrderSummary(orderId: Long): OrderSummary? =
        orderRepository.findByIdOrNull(orderId)?.let { order ->
            OrderSummary(
                orderId = order.id!!,
                buyerId = order.buyerId,
                totalAmount = order.totalAmount.setScale(2, RoundingMode.HALF_UP),
                status = order.status.name
            )
        }

    fun findDeliveredItems(sellerUserId: Long, periodStart: LocalDateTime, periodEnd: LocalDateTime): List<OrderItem> =
        orderItemRepository.findDeliveredItemsBySellerAndPeriod(
            sellerUserId,
            SettlementPeriod.toApplicationTime(periodStart),
            SettlementPeriod.toApplicationTime(periodEnd)
        )

    fun findCompletedRefunds(
        sellerUserId: Long,
        periodStart: LocalDateTime,
        periodEnd: LocalDateTime
    ): List<SettlementRefundProjection> =
        refundItemRepository.findSettlementRefundsBySellerAndPeriod(
            sellerUserId,
            SettlementPeriod.toApplicationTime(periodStart),
            SettlementPeriod.toApplicationTime(periodEnd)
        )

    fun checkTerminal(requestedReservationIds: List<String>): TerminalReservations {
        val reservationIds = requestedReservationIds.distinct()
        if (reservationIds.isEmpty()) return TerminalReservations(emptyList(), emptyList())
        val items = orderItemRepository.findByReservationIdIn(reservationIds)
        val orders = orderRepository.findAllById(items.map { it.orderId }.distinct()).associateBy { it.id!! }
        val now = LocalDateTime.now()
        val updatedBefore = now.minusDays(terminalRetentionDays)
        val deliveredBefore = RefundDeadline(refundPolicy).allWindowsClosedBefore(now.toLocalDate(), terminalRetentionDays)
        val terminal = items
            .groupBy { it.reservationId!! }
            .filterValues { held ->
                held.all { orders[it.orderId]?.isTerminalBefore(updatedBefore, deliveredBefore) == true }
            }
            .toSortedMap()
        val cancelled = terminal
            .filterValues { held -> held.any { orders[it.orderId]?.isCancelled() == true } }
            .keys
            .toList()
        return TerminalReservations(terminal.keys.toList(), cancelled)
    }

    data class OrderSummary(
        val orderId: Long,
        val buyerId: Long,
        val totalAmount: BigDecimal,
        val status: String
    )

    data class TerminalReservations(
        val terminal: List<String>,
        val cancelled: List<String>
    )

    companion object {
        const val MAX_TERMINAL_CHECK_RESERVATION_IDS = 500
    }
}
