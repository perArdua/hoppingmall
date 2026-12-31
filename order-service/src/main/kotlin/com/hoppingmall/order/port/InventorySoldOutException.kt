package com.hoppingmall.order.port

class InventorySoldOutException(
    val shortStocks: List<ShortStock> = emptyList()
) : RuntimeException("재고 예약 거절: 재고 부족")
