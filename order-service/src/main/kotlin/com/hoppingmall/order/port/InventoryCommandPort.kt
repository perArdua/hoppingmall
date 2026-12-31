package com.hoppingmall.order.port

interface InventoryCommandPort {
    fun increaseStock(productId: Long, quantity: Int, requestKey: String)
    fun confirmReservations(reservationIds: List<String>): Boolean
    fun cancelReservations(reservationIds: List<String>)
    fun cancelConfirmedReservations(reservationIds: List<String>)
    fun batchReserveStock(items: List<Pair<Long, Int>>): Map<Long, String>
}
