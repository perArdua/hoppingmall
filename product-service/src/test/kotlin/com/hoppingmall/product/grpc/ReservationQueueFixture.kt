package com.hoppingmall.product.grpc

import com.hoppingmall.product.inventory.service.InventoryRequestKeyReservation
import com.hoppingmall.product.inventory.service.InventoryReservationGate
import com.hoppingmall.product.inventory.service.InventoryReservationQueue
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.mockito.kotlin.mock

fun reservationQueue(
    gate: InventoryReservationGate = InventoryReservationGate(SimpleMeterRegistry(), 8, 0),
    requestKeyReservation: InventoryRequestKeyReservation = mock(),
    waitMs: Long = 2_000
): InventoryReservationQueue = InventoryReservationQueue(gate, requestKeyReservation, SimpleMeterRegistry(), waitMs)
