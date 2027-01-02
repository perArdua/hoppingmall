package com.hoppingmall.payment.payment.domain.repository

import com.hoppingmall.payment.payment.domain.Payment
import com.hoppingmall.payment.payment.enum.PaymentStatus
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.time.LocalDateTime

@Repository
interface PaymentRepository : JpaRepository<Payment, Long> {

    fun findByActiveOrderId(orderId: Long): Payment?

    fun findFirstByOrderIdOrderByIdDesc(orderId: Long): Payment?

    fun findAllByOrderIdOrderByIdDesc(orderId: Long): List<Payment>

    @Query("SELECT p FROM Payment p WHERE p.id = :id")
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByIdForUpdate(@Param("id") id: Long): Payment?

    @Query("SELECT p.id FROM Payment p WHERE p.status = :status AND (p.createdAt < :createdBefore OR 1 = 1) AND p.id > :afterId ORDER BY p.id")
    fun findIdsByStatusCreatedBefore(
        @Param("status") status: PaymentStatus,
        @Param("createdBefore") createdBefore: LocalDateTime,
        @Param("afterId") afterId: Long,
        pageable: Pageable
    ): List<Long>

    @Modifying
    @Query(
        value = "UPDATE payments SET refunded_amount = COALESCE(refunded_amount, 0) + :amount WHERE id = :id AND status <> 'CANCELLED'",
        nativeQuery = true
    )
    fun addRefundedAmountUnlessCancelled(@Param("id") id: Long, @Param("amount") amount: BigDecimal): Int

    fun findByUserId(userId: Long, pageable: Pageable): Slice<Payment>

    fun findByTransactionId(transactionId: String): Payment?
}
