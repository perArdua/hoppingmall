package com.hoppingmall.product.inventory.service

import com.hoppingmall.product.inventory.domain.Inventory
import com.hoppingmall.product.inventory.domain.InventoryReservation
import com.hoppingmall.product.inventory.domain.repository.InventoryRepository
import com.hoppingmall.product.inventory.domain.repository.InventoryReservationRepository
import com.hoppingmall.product.inventory.enums.ReservationStatus
import com.hoppingmall.product.support.MySqlIntegrationTestSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime
import java.util.UUID

@DisplayName("single 모드 만료 스케줄러 MySQL 통합 테스트")
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores::class)
@TestPropertySource(properties = ["inventory.mode=single"])
class ReservationExpirySchedulerMySqlIntegrationTest : MySqlIntegrationTestSupport() {

    @Autowired
    private lateinit var inventoryReservationRepository: InventoryReservationRepository

    @Autowired
    private lateinit var inventoryRepository: InventoryRepository

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    @Test
    fun 기존_만료_스케줄러는_한_주기에_상한만큼만_처리하고_나머지는_다음_주기에_처리한다() {
        inventoryRepository.saveAndFlush(Inventory.create(productId = PRODUCT_ID, stockQuantity = 10))
        val ids = (1..5).map { reservation(PRODUCT_ID, 1, ReservationStatus.RESERVED, past()) }
        val scheduler = ReservationExpiryScheduler(inventoryReservationRepository, inventoryRepository)
        ReflectionTestUtils.setField(scheduler, "expiryLimit", 3)

        transactionTemplate.execute { scheduler.expireReservations() }

        assertThat(ids.count { status(it) == "EXPIRED" }).isEqualTo(3)
        assertThat(singleStock(PRODUCT_ID)).isEqualTo(13)

        transactionTemplate.execute { scheduler.expireReservations() }

        assertThat(ids.map { status(it) }).containsOnly("EXPIRED")
        assertThat(singleStock(PRODUCT_ID)).isEqualTo(15)
    }

    @Test
    fun single_모드_만료_스케줄러는_선점_기한이_지난_CLAIMED_예약을_건드리지_않는다() {
        inventoryRepository.save(Inventory.create(productId = SINGLE_PRODUCT_ID, stockQuantity = 7))
        val reservationId = insertClaimedPastDeadline(SINGLE_PRODUCT_ID, 3)

        ReservationExpiryScheduler(inventoryReservationRepository, inventoryRepository).expireReservations()

        assertThat(status(reservationId)).isEqualTo("CLAIMED")
        assertThat(
            jdbcTemplate.queryForObject("SELECT stock_quantity FROM inventories WHERE product_id = ?", Int::class.java, SINGLE_PRODUCT_ID)
        ).isEqualTo(7)
    }

    private fun reservation(productId: Long, quantity: Int, status: ReservationStatus, expiresAt: LocalDateTime): String =
        inventoryReservationRepository.saveAndFlush(
            InventoryReservation(
                reservationId = UUID.randomUUID().toString(),
                productId = productId,
                quantity = quantity,
                status = status,
                expiresAt = expiresAt
            )
        ).reservationId

    private fun insertClaimedPastDeadline(productId: Long, quantity: Int): String {
        val reservationId = "claimed-$productId"
        val now = LocalDateTime.now()
        jdbcTemplate.update(
            """
            INSERT INTO inventory_reservations (reservation_id, product_id, quantity, status, expires_at, created_at, updated_at)
            VALUES (?, ?, ?, 'CLAIMED', ?, ?, ?)
            """.trimIndent(),
            reservationId, productId, quantity, now.minusHours(1), now.minusHours(26), now.minusHours(25)
        )
        return reservationId
    }

    private fun past(): LocalDateTime = LocalDateTime.now().minusMinutes(5)

    private fun status(reservationId: String): String =
        jdbcTemplate.queryForObject("SELECT status FROM inventory_reservations WHERE reservation_id = ?", String::class.java, reservationId)!!

    private fun singleStock(productId: Long): Int =
        jdbcTemplate.queryForObject("SELECT stock_quantity FROM inventories WHERE product_id = ?", Int::class.java, productId)!!

    companion object {
        private const val PRODUCT_ID = 4001L
        private const val SINGLE_PRODUCT_ID = 15_102L
    }
}
