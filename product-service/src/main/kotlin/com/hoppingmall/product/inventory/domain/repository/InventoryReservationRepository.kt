package com.hoppingmall.product.inventory.domain.repository

import com.hoppingmall.product.inventory.domain.InventoryReservation
import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.LocalDateTime

interface InventoryReservationRepository : JpaRepository<InventoryReservation, Long> {

    fun findByRequestKey(requestKey: String): List<InventoryReservation>

    @Query(
        """
        SELECT new com.hoppingmall.product.inventory.domain.repository.HeldQuantity(
            r.productId, SUM(r.quantity), MAX(r.createdAt)
        )
        FROM InventoryReservation r
        WHERE r.productId IN :productIds AND r.status IN (
            com.hoppingmall.product.inventory.enums.ReservationStatus.RESERVED,
            com.hoppingmall.product.inventory.enums.ReservationStatus.CLAIMED
        )
        GROUP BY r.productId
        """
    )
    fun sumHeldByProduct(@Param("productIds") productIds: Collection<Long>): List<HeldQuantity>

    @Query(
        value = """
            SELECT COUNT(*) FROM (
                SELECT 1 FROM inventory_reservations
                WHERE status IN ('RESERVED', 'CLAIMED') LIMIT :limit
            ) held
        """,
        nativeQuery = true
    )
    fun countHeldUpTo(@Param("limit") limit: Long): Long

    @Query("SELECT r.id FROM InventoryReservation r WHERE r.reservationId IN :reservationIds")
    fun findIdsByReservationIdIn(@Param("reservationIds") reservationIds: List<String>): List<Long>

    @Modifying(clearAutomatically = true)
    @Query(
        value = """
            UPDATE inventory_reservations SET request_key = NULL, updated_at = :updatedAt
            WHERE id IN (:ids) AND request_key = :requestKey
        """,
        nativeQuery = true
    )
    fun releaseRequestKey(
        @Param("ids") ids: List<Long>,
        @Param("requestKey") requestKey: String,
        @Param("updatedAt") updatedAt: LocalDateTime
    ): Int

    @Modifying(clearAutomatically = true)
    @Query(
        value = """
            UPDATE inventory_reservations FORCE INDEX (PRIMARY) SET status = 'CONFIRMED', updated_at = :updatedAt
            WHERE id IN (:ids) AND status IN (:expectedStatuses)
        """,
        nativeQuery = true
    )
    fun batchConfirmByCas(
        @Param("ids") ids: List<Long>,
        @Param("expectedStatuses") expectedStatuses: List<String>,
        @Param("updatedAt") updatedAt: LocalDateTime
    ): Int

    @Query(
        value = """
            SELECT id, product_id, quantity FROM inventory_reservations FORCE INDEX (PRIMARY)
            WHERE id IN (:ids) AND status IN ('RESERVED', 'CLAIMED')
            ORDER BY id
            FOR UPDATE
        """,
        nativeQuery = true
    )
    fun lockCancellable(@Param("ids") ids: List<Long>): List<Array<Any>>

    @Query(
        value = """
            SELECT id, product_id, quantity FROM inventory_reservations FORCE INDEX (PRIMARY)
            WHERE id IN (:ids) AND status = 'CONFIRMED'
            ORDER BY id
            FOR UPDATE
        """,
        nativeQuery = true
    )
    fun lockConfirmed(@Param("ids") ids: List<Long>): List<Array<Any>>

    @Modifying(clearAutomatically = true)
    @Query(
        value = """
            UPDATE inventory_reservations SET status = 'CANCELLED', updated_at = :updatedAt
            WHERE id IN (:ids)
        """,
        nativeQuery = true
    )
    fun cancelByIds(
        @Param("ids") ids: List<Long>,
        @Param("updatedAt") updatedAt: LocalDateTime
    ): Int

    @Query(
        """
        SELECT new com.hoppingmall.product.inventory.domain.repository.ExpiredReservation(
            r.id, r.productId, r.reservationId, r.expiresAt
        )
        FROM InventoryReservation r
        WHERE r.productId = :productId
          AND r.status = com.hoppingmall.product.inventory.enums.ReservationStatus.RESERVED
          AND r.expiresAt < :now
          AND r.expiresAt >= :afterExpiresAt
          AND (r.expiresAt > :afterExpiresAt OR r.id > :afterId)
        ORDER BY r.expiresAt, r.id
        """
    )
    fun findExpiredAfter(
        @Param("productId") productId: Long,
        @Param("now") now: LocalDateTime,
        @Param("afterExpiresAt") afterExpiresAt: LocalDateTime,
        @Param("afterId") afterId: Long,
        limit: Limit
    ): List<ExpiredReservation>

    @Query(
        value = """
            SELECT reservation_id, product_id FROM inventory_reservations
            WHERE status = 'RESERVED' AND created_at < :cutoff
            ORDER BY created_at, id LIMIT :limit
        """,
        nativeQuery = true
    )
    fun findReservedCreatedBefore(
        @Param("cutoff") cutoff: LocalDateTime,
        @Param("limit") limit: Int
    ): List<Array<Any>>

    @Query(
        value = """
            SELECT MIN(expires_at) FROM inventory_reservations
            WHERE status = 'RESERVED' AND expires_at < :now
        """,
        nativeQuery = true
    )
    fun oldestExpiredExpiresAt(@Param("now") now: LocalDateTime): LocalDateTime?

    @Query(
        value = """
            SELECT id, quantity, status FROM inventory_reservations
            WHERE id IN (:ids)
            ORDER BY id
            FOR UPDATE
        """,
        nativeQuery = true
    )
    fun lockByIds(@Param("ids") ids: List<Long>): List<Array<Any>>

    @Modifying(clearAutomatically = true)
    @Query(
        value = """
            UPDATE inventory_reservations SET status = 'CLAIMED', expires_at = :until, updated_at = :updatedAt
            WHERE id IN (:ids)
        """,
        nativeQuery = true
    )
    fun claimLockedByIds(
        @Param("ids") ids: List<Long>,
        @Param("until") until: LocalDateTime,
        @Param("updatedAt") updatedAt: LocalDateTime
    ): Int

    @Modifying(clearAutomatically = true)
    @Query(
        value = """
            UPDATE inventory_reservations SET status = 'EXPIRED', updated_at = :updatedAt
            WHERE id IN (:ids)
        """,
        nativeQuery = true
    )
    fun expireLockedByIds(
        @Param("ids") ids: List<Long>,
        @Param("updatedAt") updatedAt: LocalDateTime
    ): Int

    @Query(
        value = """
            SELECT reservation_id, product_id FROM inventory_reservations
            WHERE status = 'CLAIMED' AND expires_at < :now
            ORDER BY expires_at, id LIMIT :limit
        """,
        nativeQuery = true
    )
    fun findClaimedExpiredBefore(
        @Param("now") now: LocalDateTime,
        @Param("limit") limit: Int
    ): List<Array<Any>>

    @Query(
        value = """
            SELECT product_id, COUNT(*) FROM inventory_reservations
            WHERE status = 'RESERVED' AND expires_at < :now
            GROUP BY product_id
        """,
        nativeQuery = true
    )
    fun countExpiredGroupByProduct(@Param("now") now: LocalDateTime): List<Array<Any>>
}
