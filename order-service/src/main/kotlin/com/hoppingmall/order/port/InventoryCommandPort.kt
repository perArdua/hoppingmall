package com.hoppingmall.order.port

interface InventoryCommandPort {
    fun decreaseStock(productId: Long, quantity: Int)
    fun increaseStock(productId: Long, quantity: Int, requestKey: String)
    fun reserveStock(productId: Long, quantity: Int): String
    fun confirmReservations(reservationIds: List<String>): Boolean
    fun cancelReservations(reservationIds: List<String>)
    fun cancelConfirmedReservations(reservationIds: List<String>)
    fun batchReserveStock(items: List<Pair<Long, Int>>): Map<Long, String>
}
