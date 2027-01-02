package com.hoppingmall.order.port

class InventoryBusyException(
    val errorCode: String?,
    cause: Throwable? = null
) : RuntimeException("재고 명령 거절: 혼잡 code=$errorCode", cause)
