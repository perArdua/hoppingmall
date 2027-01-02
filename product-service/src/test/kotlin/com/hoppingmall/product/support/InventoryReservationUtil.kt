package com.hoppingmall.product.support

import com.hoppingmall.product.inventory.service.InventoryCommandService
import java.util.UUID

fun InventoryCommandService.reserveStock(productId: Long, quantity: Int): String =
    batchReserveStock(listOf(productId to quantity)).getValue(productId)

fun InventoryCommandService.batchReserveStock(items: List<Pair<Long, Int>>): Map<Long, String> =
    batchReserveStock(items, UUID.randomUUID().toString())

fun InventoryCommandService.cancelReservation(reservationId: String) = cancelReservations(listOf(reservationId))
