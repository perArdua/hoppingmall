package com.hoppingmall.order.port

import java.util.function.Predicate

class InventoryRefusalPredicate : Predicate<Throwable> {

    override fun test(throwable: Throwable): Boolean = when (throwable) {
        is InventorySoldOutException, is InventoryBusyException, is ReservationKeyConflictException -> true
        is InventoryRequestRefusedException -> throwable.status != InventoryRefusalStatus.CONFLICT
        else -> false
    }
}
